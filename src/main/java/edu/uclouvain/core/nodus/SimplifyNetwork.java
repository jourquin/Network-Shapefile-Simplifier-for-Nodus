package edu.uclouvain.core.nodus;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Scanner;
import java.util.Set;
import java.util.stream.Collectors;
import org.geotools.api.data.SimpleFeatureSource;
import org.geotools.api.data.SimpleFeatureStore;
import org.geotools.api.data.Transaction;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.api.feature.simple.SimpleFeatureType;
import org.geotools.api.feature.type.AttributeDescriptor;
import org.geotools.api.feature.type.GeometryDescriptor;
import org.geotools.data.DefaultTransaction;
import org.geotools.data.collection.ListFeatureCollection;
import org.geotools.data.shapefile.ShapefileDataStore;
import org.geotools.data.shapefile.ShapefileDataStoreFactory;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.geotools.feature.simple.SimpleFeatureBuilder;
import org.geotools.feature.simple.SimpleFeatureTypeBuilder;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryCollection;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.MultiLineString;
import org.locationtech.jts.operation.linemerge.LineMerger;

/**
 * Simplify a node/arc freight network stored as ESRI shapefiles.
 *
 * <p>
 * This Java/GeoTools implementation mirrors the Python version:
 * </p>
 * <ul>
 * <li>required layers: {@code <prefix>_polylines.shp} and
 * {@code <prefix>_points.shp};</li>
 * <li>optional connector layers, for example {@code <prefix>_conl2.shp} and
 * {@code <prefix>_conl3.shp};</li>
 * <li>nodes are removable only when {@code Tranship == 0};</li>
 * <li>the node must be touched by exactly two arcs across A + available
 * connectors;</li>
 * <li>both touching arcs must belong to the target polyline layer;</li>
 * <li>non-key attributes are compared before a merge;</li>
 * <li>the process runs in repeated passes until no more merge can be
 * performed.</li>
 * </ul>
 *
 * <p>
 * The SHP/SHX files are written with GeoTools. The DBF files of the modified
 * line and point layers are then overwritten with a small exact DBF writer that
 * reuses the original field descriptors (name, type, width, decimals). This
 * avoids widening fields such as NUM/NODE1/NODE2.
 * </p>
 */
public final class SimplifyNetwork {
	private static final Set<String> KEY_NAMES = Set.of("num", "node1", "node2");
	private static final DateTimeFormatter DBF_DATE = DateTimeFormatter.BASIC_ISO_DATE;

	private SimplifyNetwork() {
	}

	public static void main(String[] argv) throws Exception {
		Args args = Args.parse(argv);
		Stats stats = simplifyNetwork(args);
		System.out.println("Simplification summary");
		stats.asMap().forEach((k, v) -> System.out.printf("  %s: %s%n", k, v));
	}

	public static Stats simplifyNetwork(Args args) throws Exception {
		Files.createDirectories(args.outputDir);

		Path aPath = args.inputDir.resolve(args.prefix + "_polylines.shp");
		Path bPath = args.inputDir.resolve(args.prefix + "_points.shp");
		if (!Files.exists(aPath)) {
			throw new IOException("Missing required shapefile: " + aPath);
		}
		if (!Files.exists(bPath)) {
			throw new IOException("Missing required shapefile: " + bPath);
		}

		List<Path> requestedConnectorPaths = args.connectorSuffixes.stream()
				.map(s -> args.inputDir.resolve(args.prefix + "_" + s + ".shp")).toList();
		List<Path> existingConnectorPaths = new ArrayList<>();
		List<Path> missingConnectorPaths = new ArrayList<>();
		for (Path p : requestedConnectorPaths) {
			if (Files.exists(p)) {
				existingConnectorPaths.add(p);
			} else {
				missingConnectorPaths.add(p);
			}
		}
		if (args.requireConnectors && !missingConnectorPaths.isEmpty()) {
			throw new IOException("Missing required connector shapefiles: " + missingConnectorPaths);
		}

		Layer lines = readLayer(aPath);
		Layer points = readLayer(bPath);
		List<Layer> connectors = new ArrayList<>();
		for (Path p : existingConnectorPaths) {
			connectors.add(readLayer(p));
		}

		String numCol = ciColumn(lines.attributeNames, "num");
		String node1Col = ciColumn(lines.attributeNames, "node1");
		String node2Col = ciColumn(lines.attributeNames, "node2");
		String pointNumCol = ciColumn(points.attributeNames, "num");
		String transhipCol = ciColumn(points.attributeNames, "tranship");

		List<String> zCols = lines.attributeNames.stream().filter(c -> !KEY_NAMES.contains(c.toLowerCase(Locale.ROOT)))
				.toList();

		List<ConflictRow> conflictLog = new ArrayList<>();
		Set<String> skippedKeys = new HashSet<>();
		Set<Long> deletedNodes = new HashSet<>();
		int merges = 0;
		int autoMerges = 0;
		int conflictMerges = 0;

		while (true) {
			List<Candidate> pairs = candidatePairs(lines, connectors, points, node1Col, node2Col, pointNumCol,
					transhipCol);
			boolean didMerge = false;
			Set<Integer> touchedRows = new HashSet<>();

			for (Candidate candidate : pairs) {
				if (touchedRows.contains(candidate.leftLineId) || touchedRows.contains(candidate.rightLineId)) {
					continue;
				}
				Row rowI = lines.byId.get(candidate.leftLineId);
				Row rowJ = lines.byId.get(candidate.rightLineId);
				if (rowI == null || rowJ == null) {
					continue;
				}

				Object numI = rowI.get(numCol);
				Object numJ = rowJ.get(numCol);
				String skipKey = skipKey(candidate.middleNode, numI, numJ);
				if (skippedKeys.contains(skipKey)) {
					continue;
				}

				List<Diff> diffs = diffZAttributes(rowI, rowJ, zCols);
				if (args.dryRun) {
					if (!diffs.isEmpty()) {
						addDiffs(conflictLog, candidate.middleNode, numI, numJ, diffs);
					}
					continue;
				}

				Optional<AttributeChoice> choice = chooseConflictAction(args.onConflict, numI, numJ,
						candidate.middleNode, diffs, args.scanner);
				if (choice.isEmpty()) {
					skippedKeys.add(skipKey);
					addDiffs(conflictLog, candidate.middleNode, numI, numJ, diffs);
					continue;
				}

				CombinedLine combined;
				try {
					combined = combineLines(rowI, rowJ, candidate.middleNode, node1Col, node2Col);
				} catch (RuntimeException ex) {
					skippedKeys.add(skipKey);
					conflictLog.add(new ConflictRow(candidate.middleNode, numI, numJ, "__geometry_error__", "",
							ex.getMessage()));
					continue;
				}

				Row keepRow;
				Row dropRow;
				switch (args.retainId) {
				case LEFT -> {
					keepRow = rowI;
					dropRow = rowJ;
				}
				case RIGHT -> {
					keepRow = rowJ;
					dropRow = rowI;
				}
				case MIN_NUM -> {
					if (nodeKey(numI) <= nodeKey(numJ)) {
						keepRow = rowI;
						dropRow = rowJ;
					} else {
						keepRow = rowJ;
						dropRow = rowI;
					}
				}
				case MAX_NUM -> {
					if (nodeKey(numI) >= nodeKey(numJ)) {
						keepRow = rowI;
						dropRow = rowJ;
					} else {
						keepRow = rowJ;
						dropRow = rowI;
					}
				}
				default -> throw new IllegalStateException("Unexpected retain-id: " + args.retainId);
				}

				Row attrSource = choice.get() == AttributeChoice.LEFT ? rowI : rowJ;
				Object keptNum = keepRow.get(numCol);

				for (String col : zCols) {
					keepRow.put(col, attrSource.get(col));
				}
				keepRow.put(numCol, keptNum);
				keepRow.put(node1Col, combined.node1);
				keepRow.put(node2Col, combined.node2);
				keepRow.geometry = combined.geometry;

				lines.remove(dropRow.id);
				points.removeByAttribute(pointNumCol, candidate.middleNode);
				deletedNodes.add(candidate.middleNode);

				touchedRows.add(rowI.id);
				touchedRows.add(rowJ.id);
				merges++;
				if (diffs.isEmpty()) {
					autoMerges++;
				} else {
					conflictMerges++;
				}
				didMerge = true;
			}

			if (args.dryRun || !didMerge) {
				break;
			}
		}

		int remainingCandidates = candidatePairs(lines, connectors, points, node1Col, node2Col, pointNumCol,
				transhipCol).size();

		if (!args.dryRun) {
			Path outLines = args.outputDir.resolve(args.prefix + "_polylines.shp");
			Path outPoints = args.outputDir.resolve(args.prefix + "_points.shp");
			writeLayerLikeSource(lines, aPath, outLines);
			writeLayerLikeSource(points, bPath, outPoints);

			for (Path connectorPath : existingConnectorPaths) {
				copyShapefileSidecars(connectorPath, args.outputDir);
			}
		}

		Path conflictCsv = args.outputDir.resolve(args.prefix + "_merge_conflicts.csv");
		writeConflictCsv(conflictCsv, conflictLog);

		return new Stats(lines.originalSize, points.originalSize, lines.rows.size(), points.rows.size(), merges,
				autoMerges, conflictMerges, deletedNodes.size(), remainingCandidates, conflictLog.size(),
				requestedConnectorPaths.size(), existingConnectorPaths.size(),
				missingConnectorPaths.stream().map(Path::toString).collect(Collectors.joining(",")),
				conflictCsv.toString(), args.outputDir.toString());
	}

	private static Layer readLayer(Path shpPath) throws IOException {
		Charset charset = detectCharset(shpPath);
		URL url = shpPath.toUri().toURL();
		ShapefileDataStore store = new ShapefileDataStore(url);
		store.setCharset(charset);
		try {
			SimpleFeatureSource source = store.getFeatureSource();
			SimpleFeatureType schema = source.getSchema();
			GeometryDescriptor geomDescriptor = schema.getGeometryDescriptor();
			String geometryName = geomDescriptor.getLocalName();

			List<String> attributeNames = new ArrayList<>();
			for (AttributeDescriptor descriptor : schema.getAttributeDescriptors()) {
				if (!(descriptor instanceof GeometryDescriptor)) {
					attributeNames.add(descriptor.getLocalName());
				}
			}

			List<Row> rows = new ArrayList<>();
			try (SimpleFeatureIterator it = source.getFeatures().features()) {
				int id = 0;
				while (it.hasNext()) {
					SimpleFeature feature = it.next();
					Map<String, Object> attributes = new LinkedHashMap<>();
					for (String name : attributeNames) {
						attributes.put(name, feature.getAttribute(name));
					}
					Geometry geometry = (Geometry) feature.getDefaultGeometry();
					rows.add(new Row(id++, attributes, geometry));
				}
			}
			return new Layer(shpPath, schema, geometryName, attributeNames, rows, charset);
		} finally {
			store.dispose();
		}
	}

	private static List<Candidate> candidatePairs(Layer lines, List<Layer> connectorLayers, Layer points,
			String node1Col, String node2Col, String pointNumCol, String transhipCol) {
		Map<Long, Object> transhipByNode = new HashMap<>();
		for (Row row : points.rows) {
			transhipByNode.put(nodeKey(row.get(pointNumCol)), row.get(transhipCol));
		}

		Map<Long, List<Touch>> incidence = buildIncidence(lines, connectorLayers, node1Col, node2Col);
		List<Candidate> pairs = new ArrayList<>();
		for (Map.Entry<Long, List<Touch>> entry : incidence.entrySet()) {
			long node = entry.getKey();
			Object tranship = transhipByNode.get(node);
			if (tranship == null || !isZero(tranship)) {
				continue;
			}
			List<Touch> touching = entry.getValue();
			if (touching.size() != 2) {
				continue;
			}
			if (touching.get(0).layerKind != LayerKind.A || touching.get(1).layerKind != LayerKind.A) {
				continue;
			}
			int i = touching.get(0).rowId;
			int j = touching.get(1).rowId;
			if (i != j) {
				pairs.add(new Candidate(node, i, j));
			}
		}
		return pairs;
	}

	private static Map<Long, List<Touch>> buildIncidence(Layer lines, List<Layer> connectorLayers, String node1Col,
			String node2Col) {
		Map<Long, List<Touch>> incidence = new LinkedHashMap<>();
		for (Row row : lines.rows) {
			addTouch(incidence, nodeKey(row.get(node1Col)), new Touch(LayerKind.A, row.id));
			addTouch(incidence, nodeKey(row.get(node2Col)), new Touch(LayerKind.A, row.id));
		}
		for (int layerIndex = 0; layerIndex < connectorLayers.size(); layerIndex++) {
			Layer connector = connectorLayers.get(layerIndex);
			String cNode1 = ciColumn(connector.attributeNames, "node1");
			String cNode2 = ciColumn(connector.attributeNames, "node2");
			for (Row row : connector.rows) {
				addTouch(incidence, nodeKey(row.get(cNode1)), new Touch(LayerKind.CONNECTOR, row.id));
				addTouch(incidence, nodeKey(row.get(cNode2)), new Touch(LayerKind.CONNECTOR, row.id));
			}
		}
		return incidence;
	}

	private static void addTouch(Map<Long, List<Touch>> incidence, long node, Touch touch) {
		incidence.computeIfAbsent(node, k -> new ArrayList<>()).add(touch);
	}

	private static List<Diff> diffZAttributes(Row rowA, Row rowB, List<String> zCols) {
		List<Diff> diffs = new ArrayList<>();
		for (String col : zCols) {
			Object a = rowA.get(col);
			Object b = rowB.get(col);
			if (!sameValue(a, b)) {
				diffs.add(new Diff(col, a, b));
			}
		}
		return diffs;
	}

	private static Optional<AttributeChoice> chooseConflictAction(ConflictPolicy policy, Object numA, Object numB,
			long middleNode, List<Diff> diffs, Scanner scanner) {
		if (diffs.isEmpty()) {
			return Optional.of(AttributeChoice.LEFT);
		}
		return switch (policy) {
		case SKIP -> Optional.empty();
		case KEEP_LEFT -> Optional.of(AttributeChoice.LEFT);
		case KEEP_RIGHT -> Optional.of(AttributeChoice.RIGHT);
		case PROMPT -> promptConflict(numA, numB, middleNode, diffs, scanner);
		};
	}

	private static Optional<AttributeChoice> promptConflict(Object numA, Object numB, long middleNode, List<Diff> diffs,
			Scanner scanner) {
		System.out.println();
		System.out.println("Attribute conflict at node " + middleNode);
		System.out.println("  line 1 NUM=" + numA);
		System.out.println("  line 2 NUM=" + numB);
		for (Diff diff : diffs) {
			System.out.printf("  %s: %s  <>  %s%n", diff.attribute, diff.leftValue, diff.rightValue);
		}
		System.out.print("Merge these two lines? [y/N] ");
		String merge = scanner.nextLine().trim().toLowerCase(Locale.ROOT);
		if (!Set.of("y", "yes").contains(merge)) {
			return Optional.empty();
		}
		System.out.print("Keep attributes from line [1/2]? ");
		String keep = scanner.nextLine().trim();
		return Optional.of("2".equals(keep) ? AttributeChoice.RIGHT : AttributeChoice.LEFT);
	}

	private static CombinedLine combineLines(Row rowA, Row rowB, long middleNode, String node1Col, String node2Col) {
		long aN1 = nodeKey(rowA.get(node1Col));
		long aN2 = nodeKey(rowA.get(node2Col));
		long bN1 = nodeKey(rowB.get(node1Col));
		long bN2 = nodeKey(rowB.get(node2Col));

		long aOuter = aN1 == middleNode ? aN2 : aN1;
		long bOuter = bN1 == middleNode ? bN2 : bN1;

		Coordinate[] coordsA = orientCoordsByNodes(rowA, node1Col, node2Col, aOuter, middleNode);
		Coordinate[] coordsB = orientCoordsByNodes(rowB, node1Col, node2Col, middleNode, bOuter);

		List<Coordinate> merged = new ArrayList<>();
		for (int i = 0; i < coordsA.length - 1; i++) {
			merged.add(new Coordinate(coordsA[i]));
		}
		for (Coordinate coordinate : coordsB) {
			merged.add(new Coordinate(coordinate));
		}

		GeometryFactory factory = rowA.geometry != null ? rowA.geometry.getFactory() : new GeometryFactory();
		return new CombinedLine(factory.createLineString(merged.toArray(Coordinate[]::new)), aOuter, bOuter);
	}

	private static Coordinate[] orientCoordsByNodes(Row row, String node1Col, String node2Col, long fromNode,
			long toNode) {
		long n1 = nodeKey(row.get(node1Col));
		long n2 = nodeKey(row.get(node2Col));
		Coordinate[] coords = flattenLineString(row.geometry).getCoordinates();
		if (n1 == fromNode && n2 == toNode) {
			return coords;
		}
		if (n1 == toNode && n2 == fromNode) {
			Coordinate[] reversed = coords.clone();
			Collections.reverse(Arrays.asList(reversed));
			return reversed;
		}
		throw new IllegalArgumentException("Line " + row.get("NUM") + " does not connect expected nodes " + fromNode
				+ " -> " + toNode + "; row has " + n1 + " -> " + n2);
	}

	private static LineString flattenLineString(Geometry geometry) {
		if (geometry instanceof LineString lineString) {
			return lineString;
		}
		if (geometry instanceof MultiLineString multiLineString) {
			if (multiLineString.getNumGeometries() == 1) {
				return (LineString) multiLineString.getGeometryN(0);
			}
			LineMerger merger = new LineMerger();
			merger.add(multiLineString);
			Collection<?> merged = merger.getMergedLineStrings();
			if (merged.size() == 1) {
				return (LineString) merged.iterator().next();
			}
		}
		throw new IllegalArgumentException(
				"Expected a LineString-like geometry, got " + (geometry == null ? "null" : geometry.getGeometryType()));
	}

	private static void writeLayerLikeSource(Layer layer, Path sourcePath, Path outputPath) throws Exception {
		removeShapefileSidecars(outputPath);

		SimpleFeatureType targetType = typeForOutput(layer.schema,
				outputPath.getFileName().toString().replaceFirst("\\.shp$", ""));
		ShapefileDataStoreFactory factory = new ShapefileDataStoreFactory();
		Map<String, Object> params = new HashMap<>();
		params.put("url", outputPath.toUri().toURL());
		params.put("create spatial index", Boolean.TRUE);

		ShapefileDataStore outStore = (ShapefileDataStore) factory.createNewDataStore(params);
		outStore.setCharset(layer.charset);
		try {
			outStore.createSchema(targetType);
			ListFeatureCollection collection = new ListFeatureCollection(targetType);
			SimpleFeatureBuilder builder = new SimpleFeatureBuilder(targetType);
			for (Row row : layer.rows) {
				builder.reset();
				for (AttributeDescriptor descriptor : targetType.getAttributeDescriptors()) {
					Object value;
					if (descriptor instanceof GeometryDescriptor) {
						value = geometryForTargetSchema(row.geometry, descriptor.getType().getBinding());
					} else {
						value = coerceValueForFeature(row.get(descriptor.getLocalName()),
								descriptor.getType().getBinding());
					}
					builder.add(value);
				}
				SimpleFeature feature = builder.buildFeature(null);
				collection.add(feature);
			}

			String typeName = outStore.getTypeNames()[0];
			SimpleFeatureSource featureSource = outStore.getFeatureSource(typeName);
			if (!(featureSource instanceof SimpleFeatureStore featureStore)) {
				throw new IOException("Output shapefile is not writable: " + outputPath);
			}
			try (Transaction transaction = new DefaultTransaction("create")) {
				featureStore.setTransaction(transaction);
				featureStore.addFeatures(collection);
				transaction.commit();
			}
		} finally {
			outStore.dispose();
		}

		// Preserve .prj/.cpg and overwrite the DBF with exact source field descriptors.
		copyKnownSidecar(sourcePath, outputPath, ".prj");
		copyKnownSidecar(sourcePath, outputPath, ".cpg");
		writeExactDbf(layer.rows, replaceExtension(sourcePath, ".dbf"), replaceExtension(outputPath, ".dbf"),
				layer.charset);

		verifyDbfSignature(replaceExtension(sourcePath, ".dbf"), replaceExtension(outputPath, ".dbf"));
	}

	private static Path replaceExtension(Path path, String newExtension) {
		String fileName = path.getFileName().toString();

		int dot = fileName.lastIndexOf('.');
		String baseName = dot >= 0 ? fileName.substring(0, dot) : fileName;

		Path parent = path.getParent();
		String newFileName = baseName + newExtension;

		return parent == null ? Path.of(newFileName) : parent.resolve(newFileName);
	}

	private static SimpleFeatureType typeForOutput(SimpleFeatureType sourceType, String typeName) {
		SimpleFeatureTypeBuilder builder = new SimpleFeatureTypeBuilder();
		builder.init(sourceType);
		builder.setName(typeName);
		return builder.buildFeatureType();
	}

	private static Object geometryForTargetSchema(Geometry geometry, Class<?> targetBinding) {
		if (geometry == null) {
			return null;
		}
		if (targetBinding.isInstance(geometry)) {
			return geometry;
		}
		GeometryFactory factory = geometry.getFactory();
		if (MultiLineString.class.isAssignableFrom(targetBinding) && geometry instanceof LineString lineString) {
			return factory.createMultiLineString(new LineString[] { lineString });
		}
		if (LineString.class.isAssignableFrom(targetBinding) && geometry instanceof MultiLineString) {
			return flattenLineString(geometry);
		}
		if (GeometryCollection.class.isAssignableFrom(targetBinding)) {
			return geometry;
		}
		return geometry;
	}

	private static Object coerceValueForFeature(Object value, Class<?> binding) {
		if (value == null || binding == null || binding.isInstance(value)) {
			return value;
		}
		try {
			if (Number.class.isAssignableFrom(binding) && value instanceof Number n) {
				if (binding == Integer.class)
					return n.intValue();
				if (binding == Long.class)
					return n.longValue();
				if (binding == Short.class)
					return n.shortValue();
				if (binding == Byte.class)
					return n.byteValue();
				if (binding == Float.class)
					return n.floatValue();
				if (binding == Double.class)
					return n.doubleValue();
				if (binding == BigDecimal.class)
					return BigDecimal.valueOf(n.doubleValue());
			}
			if (binding == String.class) {
				return String.valueOf(value);
			}
			if ((binding == Boolean.class || binding == boolean.class) && value instanceof String s) {
				return Set.of("true", "t", "yes", "y", "1").contains(s.trim().toLowerCase(Locale.ROOT));
			}
		} catch (RuntimeException ignored) {
			// Let GeoTools try the original value.
		}
		return value;
	}

	private static void writeConflictCsv(Path csvPath, List<ConflictRow> conflictLog) throws IOException {
		Files.createDirectories(csvPath.getParent());
		try (BufferedWriter writer = Files.newBufferedWriter(csvPath, StandardCharsets.UTF_8)) {
			writer.write("middle_node,num_left,num_right,attribute,left_value,right_value");
			writer.newLine();
			for (ConflictRow row : conflictLog) {
				writer.write(csv(row.middleNode));
				writer.write(',');
				writer.write(csv(row.numLeft));
				writer.write(',');
				writer.write(csv(row.numRight));
				writer.write(',');
				writer.write(csv(row.attribute));
				writer.write(',');
				writer.write(csv(row.leftValue));
				writer.write(',');
				writer.write(csv(row.rightValue));
				writer.newLine();
			}
		}
	}

	private static String csv(Object value) {
		String s = value == null ? "" : String.valueOf(value);
		if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
			return '"' + s.replace("\"", "\"\"") + '"';
		}
		return s;
	}

	private static void addDiffs(List<ConflictRow> conflictLog, long middleNode, Object numI, Object numJ,
			List<Diff> diffs) {
		for (Diff diff : diffs) {
			conflictLog.add(new ConflictRow(middleNode, numI, numJ, diff.attribute, diff.leftValue, diff.rightValue));
		}
	}

	private static String skipKey(long middleNode, Object numI, Object numJ) {
		long a = nodeKey(numI);
		long b = nodeKey(numJ);
		return middleNode + ":" + Math.min(a, b) + ":" + Math.max(a, b);
	}

	private static boolean sameValue(Object a, Object b) {
		if (a == null && b == null) {
			return true;
		}
		if (a == null || b == null) {
			return false;
		}
		if (a instanceof Number na && b instanceof Number nb) {
			BigDecimal da = new BigDecimal(na.toString());
			BigDecimal db = new BigDecimal(nb.toString());
			return da.compareTo(db) == 0;
		}
		return Objects.equals(a, b);
	}

	private static boolean isZero(Object value) {
		if (value == null) {
			return false;
		}
		if (value instanceof Number n) {
			return BigDecimal.valueOf(n.doubleValue()).compareTo(BigDecimal.ZERO) == 0;
		}
		return "0".equals(value.toString().trim());
	}

	private static long nodeKey(Object value) {
		if (value == null) {
			throw new IllegalArgumentException("Node id is null");
		}
		if (value instanceof Number n) {
			double d = n.doubleValue();
			if (Double.isNaN(d)) {
				throw new IllegalArgumentException("Node id is NaN");
			}
			return Math.round(d);
		}
		return Long.parseLong(value.toString().trim());
	}

	private static String ciColumn(Collection<String> names, String wanted) {
		for (String name : names) {
			if (name.equalsIgnoreCase(wanted)) {
				return name;
			}
		}
		throw new IllegalArgumentException("Column " + wanted + " not found. Available columns: " + names);
	}

	private static Charset detectCharset(Path shpPath) {
		Path cpg = shpPath.resolveSibling(baseName(shpPath) + ".cpg");
		if (Files.exists(cpg)) {
			try {
				String token = Files.readString(cpg, StandardCharsets.US_ASCII).trim();
				if (!token.isEmpty()) {
					if (token.matches("\\d+")) {
						return Charset.forName("windows-" + token);
					}
					return Charset.forName(token);
				}
			} catch (Exception ignored) {
				// Fall back below.
			}
		}
		return StandardCharsets.ISO_8859_1;
	}

	private static String baseName(Path path) {
		String name = path.getFileName().toString();
		int dot = name.lastIndexOf('.');
		return dot >= 0 ? name.substring(0, dot) : name;
	}

	private static void copyShapefileSidecars(Path inputShp, Path outputDir) throws IOException {
		String base = baseName(inputShp);
		try (var stream = Files.list(inputShp.getParent())) {
			for (Path p : stream.filter(
					p -> p.getFileName().toString().equals(base) || p.getFileName().toString().startsWith(base + "."))
					.toList()) {
				Files.copy(p, outputDir.resolve(p.getFileName()), StandardCopyOption.REPLACE_EXISTING,
						StandardCopyOption.COPY_ATTRIBUTES);
			}
		}
	}

	private static void removeShapefileSidecars(Path outputShp) throws IOException {
		Path parent = outputShp.getParent();
		if (parent == null || !Files.exists(parent)) {
			return;
		}
		String base = baseName(outputShp);
		try (var stream = Files.list(parent)) {
			for (Path p : stream.filter(
					p -> p.getFileName().toString().equals(base) || p.getFileName().toString().startsWith(base + "."))
					.toList()) {
				Files.deleteIfExists(p);
			}
		}
	}

	private static void copyKnownSidecar(Path sourceShp, Path outputShp, String suffix) throws IOException {
		Path src = sourceShp.resolveSibling(baseName(sourceShp) + suffix);
		Path dst = outputShp.resolveSibling(baseName(outputShp) + suffix);
		if (Files.exists(src)) {
			Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
		}
	}

	// ---------------------------------------------------------------------
	// Exact DBF writer
	// ---------------------------------------------------------------------

	private static DbfSpec readDbfSpec(Path dbfPath) throws IOException {
		byte[] bytes = Files.readAllBytes(dbfPath);
		if (bytes.length < 33) {
			throw new IOException("Invalid DBF file: " + dbfPath);
		}
		byte[] headerPrefix = Arrays.copyOfRange(bytes, 0, 32);
		int headerLength = littleShort(headerPrefix, 8);
		int fieldCount = (headerLength - 33) / 32;
		List<DbfField> fields = new ArrayList<>();
		int offset = 32;
		for (int i = 0; i < fieldCount; i++) {
			byte[] descriptor = Arrays.copyOfRange(bytes, offset, offset + 32);
			String name = readDbfFieldName(descriptor);
			char type = (char) descriptor[11];
			int length = Byte.toUnsignedInt(descriptor[16]);
			int decimal = Byte.toUnsignedInt(descriptor[17]);
			fields.add(new DbfField(name, type, length, decimal, descriptor));
			offset += 32;
		}
		return new DbfSpec(headerPrefix, fields);
	}

	private static String readDbfFieldName(byte[] descriptor) {
		int end = 0;
		while (end < 11 && descriptor[end] != 0) {
			end++;
		}
		return new String(descriptor, 0, end, StandardCharsets.US_ASCII).trim();
	}

	private static void writeExactDbf(List<Row> rows, Path sourceDbf, Path outputDbf, Charset charset)
			throws IOException {
		DbfSpec spec = readDbfSpec(sourceDbf);
		int recordLength = 1 + spec.fields.stream().mapToInt(f -> f.length).sum();
		int headerLength = 32 + spec.fields.size() * 32 + 1;

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] header = spec.headerPrefix.clone();
		LocalDate today = LocalDate.now();
		header[1] = (byte) (today.getYear() - 1900);
		header[2] = (byte) today.getMonthValue();
		header[3] = (byte) today.getDayOfMonth();
		putLittleInt(header, 4, rows.size());
		putLittleShort(header, 8, headerLength);
		putLittleShort(header, 10, recordLength);
		out.write(header);
		for (DbfField field : spec.fields) {
			out.write(field.rawDescriptor);
		}
		out.write(0x0D);

		for (Row row : rows) {
			out.write(0x20); // not deleted
			for (DbfField field : spec.fields) {
				byte[] formatted = formatDbfField(row.get(field.name), field, charset);
				out.write(formatted);
			}
		}
		out.write(0x1A);
		Files.write(outputDbf, out.toByteArray());
	}

	private static byte[] formatDbfField(Object value, DbfField field, Charset charset) {
		byte[] result = new byte[field.length];
		Arrays.fill(result, (byte) ' ');
		if (value == null) {
			return result;
		}
		String text;
		char type = Character.toUpperCase(field.type);
		switch (type) {
		case 'C' -> {
			text = String.valueOf(value);
			byte[] bytes = text.getBytes(charset);
			System.arraycopy(bytes, 0, result, 0, Math.min(bytes.length, result.length));
			return result;
		}
		case 'N', 'F' -> {
			text = formatDbfNumber(value, field.decimal);
			byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
			if (bytes.length > result.length) {
				Arrays.fill(result, (byte) '*');
				return result;
			}
			System.arraycopy(bytes, 0, result, result.length - bytes.length, bytes.length);
			return result;
		}
		case 'L' -> {
			result[0] = logicalDbfByte(value);
			return result;
		}
		case 'D' -> {
			text = formatDbfDate(value);
			byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
			System.arraycopy(bytes, 0, result, 0, Math.min(bytes.length, result.length));
			return result;
		}
		default -> {
			text = String.valueOf(value);
			byte[] bytes = text.getBytes(charset);
			System.arraycopy(bytes, 0, result, 0, Math.min(bytes.length, result.length));
			return result;
		}
		}
	}

	private static String formatDbfNumber(Object value, int decimals) {
		BigDecimal decimal;
		if (value instanceof Number n) {
			decimal = new BigDecimal(n.toString());
		} else {
			decimal = new BigDecimal(value.toString().trim());
		}
		decimal = decimal.setScale(decimals, RoundingMode.HALF_UP);
		return decimals == 0 ? decimal.toBigInteger().toString() : decimal.toPlainString();
	}

	private static byte logicalDbfByte(Object value) {
		if (value instanceof Boolean b) {
			return (byte) (b ? 'T' : 'F');
		}
		String s = value.toString().trim().toLowerCase(Locale.ROOT);
		return (byte) (Set.of("true", "t", "yes", "y", "1").contains(s) ? 'T' : 'F');
	}

	private static String formatDbfDate(Object value) {
		if (value instanceof java.sql.Date d) {
			return d.toLocalDate().format(DBF_DATE);
		}
		if (value instanceof Date d) {
			return d.toInstant().atZone(ZoneId.systemDefault()).toLocalDate().format(DBF_DATE);
		}
		if (value instanceof LocalDate d) {
			return d.format(DBF_DATE);
		}
		String s = value.toString().trim();
		if (s.matches("\\d{8}")) {
			return s;
		}
		return LocalDate.parse(s).format(DBF_DATE);
	}

	private static void verifyDbfSignature(Path sourceDbf, Path outputDbf) throws IOException {
		List<String> src = dbfSignature(sourceDbf);
		List<String> out = dbfSignature(outputDbf);
		if (!src.equals(out)) {
			throw new IOException(
					"Output DBF schema does not match source DBF schema.\nSource: " + src + "\nOutput: " + out);
		}
	}

	private static List<String> dbfSignature(Path dbfPath) throws IOException {
		return readDbfSpec(dbfPath).fields.stream().map(f -> f.name + "," + f.type + "," + f.length + "," + f.decimal)
				.toList();
	}

	private static int littleShort(byte[] bytes, int offset) {
		return ByteBuffer.wrap(bytes, offset, 2).order(ByteOrder.LITTLE_ENDIAN).getShort() & 0xFFFF;
	}

	private static void putLittleInt(byte[] bytes, int offset, int value) {
		ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value);
	}

	private static void putLittleShort(byte[] bytes, int offset, int value) {
		ByteBuffer.wrap(bytes, offset, 2).order(ByteOrder.LITTLE_ENDIAN).putShort((short) value);
	}

	// ---------------------------------------------------------------------
	// Data classes and CLI
	// ---------------------------------------------------------------------

	public static final class Args {
		Path inputDir;
		Path outputDir;
		String prefix;
		List<String> connectorSuffixes = new ArrayList<>(List.of("conl2", "conl3"));
		ConflictPolicy onConflict = ConflictPolicy.SKIP;
		RetainId retainId = RetainId.LEFT;
		boolean dryRun = false;
		boolean requireConnectors = false;
		Scanner scanner = new Scanner(System.in);

		static Args parse(String[] argv) {
			Args args = new Args();
			Map<String, String> values = new LinkedHashMap<>();
			Set<String> flags = new LinkedHashSet<>();
			for (int i = 0; i < argv.length; i++) {
				String token = argv[i];
				if (!token.startsWith("--")) {
					throw new IllegalArgumentException("Unexpected argument: " + token);
				}
				if (Set.of("--dry-run", "--require-connectors", "--help", "-h").contains(token)) {
					flags.add(token);
					continue;
				}
				if (i + 1 >= argv.length) {
					throw new IllegalArgumentException("Missing value for " + token);
				}
				values.put(token, argv[++i]);
			}
			if (flags.contains("--help") || flags.contains("-h")) {
				printUsageAndExit();
			}
			args.inputDir = requiredPath(values, "--input-dir");
			args.outputDir = requiredPath(values, "--output-dir");
			args.prefix = requiredString(values, "--prefix");

			if (values.containsKey("--connectors")) {
				String raw = values.get("--connectors").trim();
				if (raw.isEmpty() || raw.equalsIgnoreCase("none")) {
					args.connectorSuffixes = new ArrayList<>();
				} else {
					args.connectorSuffixes = Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty())
							.collect(Collectors.toCollection(ArrayList::new));
				}
			}
			if (values.containsKey("--on-conflict")) {
				args.onConflict = ConflictPolicy.fromCli(values.get("--on-conflict"));
			}
			if (values.containsKey("--retain-id")) {
				args.retainId = RetainId.fromCli(values.get("--retain-id"));
			}
			args.dryRun = flags.contains("--dry-run");
			args.requireConnectors = flags.contains("--require-connectors");
			return args;
		}

		private static Path requiredPath(Map<String, String> values, String key) {
			return Path.of(requiredString(values, key));
		}

		private static String requiredString(Map<String, String> values, String key) {
			String value = values.get(key);
			if (value == null || value.isBlank()) {
				throw new IllegalArgumentException("Missing required option " + key + "\n" + usage());
			}
			return value;
		}

		private static void printUsageAndExit() {
			System.out.println(usage());
			System.exit(0);
		}

		private static String usage() {
			return "Usage:\n" + "  java -jar freight-network-simplifier-java-1.0.0.jar \\\n"
					+ "    --input-dir <dir> --output-dir <dir> --prefix <prefix> [options]\n\n" + "Options:\n"
					+ "  --connectors conl2,conl3       Connector suffixes. Default: conl2,conl3. Use '' or none for no connectors.\n"
					+ "  --require-connectors           Treat missing connector shapefiles as an error.\n"
					+ "  --on-conflict skip|prompt|keep-left|keep-right   Default: skip.\n"
					+ "  --retain-id left|right|min-num|max-num            Default: left.\n"
					+ "  --dry-run                      Report candidates/conflicts without writing simplified layers.\n";
		}
	}

	private enum ConflictPolicy {
		SKIP, PROMPT, KEEP_LEFT, KEEP_RIGHT;

		static ConflictPolicy fromCli(String value) {
			return switch (value) {
			case "skip" -> SKIP;
			case "prompt" -> PROMPT;
			case "keep-left" -> KEEP_LEFT;
			case "keep-right" -> KEEP_RIGHT;
			default -> throw new IllegalArgumentException("Invalid --on-conflict: " + value);
			};
		}
	}

	private enum RetainId {
		LEFT, RIGHT, MIN_NUM, MAX_NUM;

		static RetainId fromCli(String value) {
			return switch (value) {
			case "left" -> LEFT;
			case "right" -> RIGHT;
			case "min-num" -> MIN_NUM;
			case "max-num" -> MAX_NUM;
			default -> throw new IllegalArgumentException("Invalid --retain-id: " + value);
			};
		}
	}

	private enum AttributeChoice {
		LEFT, RIGHT
	}

	private enum LayerKind {
		A, CONNECTOR
	}

	private static final class Layer {
		final Path path;
		final SimpleFeatureType schema;
		final String geometryName;
		final List<String> attributeNames;
		final List<Row> rows;
		final Map<Integer, Row> byId = new LinkedHashMap<>();
		final Charset charset;
		final int originalSize;

		Layer(Path path, SimpleFeatureType schema, String geometryName, List<String> attributeNames, List<Row> rows,
				Charset charset) {
			this.path = path;
			this.schema = schema;
			this.geometryName = geometryName;
			this.attributeNames = attributeNames;
			this.rows = rows;
			this.charset = charset;
			this.originalSize = rows.size();
			rebuildIndex();
		}

		void remove(int rowId) {
			Row row = byId.remove(rowId);
			if (row != null) {
				rows.remove(row);
			}
		}

		void removeByAttribute(String attributeName, long value) {
			Row found = null;
			for (Row row : rows) {
				if (nodeKey(row.get(attributeName)) == value) {
					found = row;
					break;
				}
			}
			if (found != null) {
				remove(found.id);
			}
		}

		void rebuildIndex() {
			byId.clear();
			for (Row row : rows) {
				byId.put(row.id, row);
			}
		}
	}

	private static final class Row {
		final int id;
		final Map<String, Object> attributes;
		final Map<String, String> lowerNameLookup;
		Geometry geometry;

		Row(int id, Map<String, Object> attributes, Geometry geometry) {
			this.id = id;
			this.attributes = attributes;
			this.geometry = geometry;
			this.lowerNameLookup = new HashMap<>();
			for (String name : attributes.keySet()) {
				lowerNameLookup.put(name.toLowerCase(Locale.ROOT), name);
			}
		}

		Object get(String name) {
			String actual = attributes.containsKey(name) ? name : lowerNameLookup.get(name.toLowerCase(Locale.ROOT));
			if (actual == null) {
				return null;
			}
			return attributes.get(actual);
		}

		void put(String name, Object value) {
			String actual = attributes.containsKey(name) ? name : lowerNameLookup.get(name.toLowerCase(Locale.ROOT));
			if (actual == null) {
				actual = name;
				lowerNameLookup.put(name.toLowerCase(Locale.ROOT), name);
			}
			attributes.put(actual, value);
		}
	}

	private record Touch(LayerKind layerKind, int rowId) {
	}

	private record Candidate(long middleNode, int leftLineId, int rightLineId) {
	}

	private record Diff(String attribute, Object leftValue, Object rightValue) {
	}

	private record CombinedLine(LineString geometry, long node1, long node2) {
	}

	private record ConflictRow(long middleNode, Object numLeft, Object numRight, String attribute, Object leftValue,
			Object rightValue) {
	}

	private record DbfField(String name, char type, int length, int decimal, byte[] rawDescriptor) {
	}

	private record DbfSpec(byte[] headerPrefix, List<DbfField> fields) {
	}

	public record Stats(int inputLines, int inputPoints, int outputLines, int outputPoints, int merges, int autoMerges,
			int conflictMerges, int deletedNodes, int remainingCandidates, int conflictRowsWritten,
			int connectorLayersRequested, int connectorLayersUsed, String connectorLayersMissing, String conflictCsv,
			String outputDir) {
		Map<String, Object> asMap() {
			Map<String, Object> map = new LinkedHashMap<>();
			map.put("input_lines", inputLines);
			map.put("input_points", inputPoints);
			map.put("output_lines", outputLines);
			map.put("output_points", outputPoints);
			map.put("merges", merges);
			map.put("auto_merges", autoMerges);
			map.put("conflict_merges", conflictMerges);
			map.put("deleted_nodes", deletedNodes);
			map.put("remaining_candidates", remainingCandidates);
			map.put("conflict_rows_written", conflictRowsWritten);
			map.put("connector_layers_requested", connectorLayersRequested);
			map.put("connector_layers_used", connectorLayersUsed);
			map.put("connector_layers_missing", connectorLayersMissing);
			map.put("conflict_csv", conflictCsv);
			map.put("output_dir", outputDir);
			return map;
		}
	}
}
