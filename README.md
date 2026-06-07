# Network Shapefile Simplifier for Nodus

Tools for simplifying [Nodus](https://nodus.uclouvain.be) compatible digitized freight transport networks stored as ESRI Shapefiles.

This repository contains two implementations of the same simplification logic:

- a **Python** command-line script using GeoPandas, Shapely, pandas, and pyshp;
- a **Java** command-line implementation based on Maven and GeoTools.

> [!NOTE]
>**Since Nodus 8.3 Build20260607, [a full Groovy implementation](https://github.com/jourquin/Nodus/blob/master/scripts/NetworkSimplifier.md) of this tool is provided with the Nodus distribution. Because it runs directly in the Nodus environment with an open project, this script auto-detects the layers to simplify, making the Java and Python implementations provided in this repository obsolete.**
 




Both implementations simplify a node/arc freight network by removing unnecessary intermediate transit nodes and merging the two connected polyline objects when the merge is topologically safe. They were designed for ETISPlus Nodus-compatible freight network layer sets such as `iww_*`, `rail_*`, and `road_*`, but can be reused for any layer set that follows the same naming and attribute conventions.


## Input layer convention

For a given prefix, for example `iww`, the input directory must contain the target polyline and point layers:

```text
iww_polylines.shp
iww_polylines.shx
iww_polylines.dbf

iww_points.shp
iww_points.shx
iww_points.dbf
```

Connector layers are optional. If present, they are used to prevent unsafe merges at nodes connected to external objects:

```text
iww_conl2.shp
iww_conl2.shx
iww_conl2.dbf

iww_conl3.shp
iww_conl3.shx
iww_conl3.dbf
```

Projection and codepage files such as `.prj` and `.cpg` are copied when present.

The same convention can be used for other prefixes:

```text
rail_polylines.shp
rail_points.shp
rail_conl2.shp     # optional
rail_conl3.shp     # optional

road_polylines.shp
road_points.shp
road_conl2.shp     # optional
road_conl3.shp     # optional
```

## Merge rule

Two objects in `<prefix>_polylines` can be merged when:

1. they meet at a node stored in `<prefix>_points`;
2. the node has `Tranship == 0`;
3. exactly two arcs touch the node across:
   - `<prefix>_polylines`, and
   - all available connector layers requested through `--connectors`;
4. both touching arcs are in `<prefix>_polylines`, not in connector layers;
5. the two target polylines can be geometrically merged while preserving the visual path of the original two objects.

If connector layers are absent, the tools evaluate the incidence using the polyline layer alone. If connector layers are present, they are used to block unsafe merges.

When a merge is performed:

- the two line geometries are concatenated into a single line geometry;
- one of the original `NUM` identifiers is retained;
- `NODE1` and `NODE2` are updated to the new start and end nodes;
- the dropped polyline is removed;
- the intermediate node is removed from `<prefix>_points`;
- the process is repeated until no more eligible nodes can be removed.

## Attributes of interest

### `<prefix>_polylines`

| Field | Description |
|---|---|
| `NUM` | Unique identifier of the polyline. |
| `NODE1` | Identifier of the start node. |
| `NODE2` | Identifier of the end node. |
| other fields | Descriptive attributes compared before merging. |

### `<prefix>_points`

| Field | Description |
|---|---|
| `NUM` | Unique identifier of the node. |
| `Tranship` | If `0`, the node may be considered a simple transit node. Other values prevent deletion. |

### Connector layers, for example `<prefix>_conl2` and `<prefix>_conl3`

| Field | Description |
|---|---|
| `NUM` | Unique identifier of the connector object. |
| `NODE1` | Identifier of the start node. |
| `NODE2` | Identifier of the end node. |

Field matching is case-insensitive, so `NUM`, `num`, `Node1`, and `NODE1` are accepted.

## Attribute conflict handling

The fields `NUM`, `NODE1`, `NODE2`, and geometry are treated as key/network fields. All other fields in `<prefix>_polylines` are treated as descriptive attributes.

Before merging two polylines, all descriptive attributes are compared:

- if all descriptive attributes are equal, the merge is automatic;
- if one or more attributes differ, the behavior depends on `--on-conflict`.

Available conflict policies are:

| Policy | Behavior |
|---|---|
| `skip` | Do not merge the two lines; write the differences to a CSV file. This is the default and safest mode. |
| `prompt` | Ask interactively whether to merge and which line's attributes to keep. |
| `keep-left` | Merge and keep the descriptive attributes from the first candidate line. |
| `keep-right` | Merge and keep the descriptive attributes from the second candidate line. |

Conflicts are written to:

```text
<prefix>_merge_conflicts.csv
```

with the following columns:

```text
middle_node,num_left,num_right,attribute,left_value,right_value
```

## DBF schema preservation

Both implementations try to preserve the original DBF field descriptors of the simplified layers. 

The Python implementation uses `pyshp` to write the final shapefile records and explicitly copies the source DBF field names, field order, types, widths, and decimal precision.

The Java implementation writes the SHP and SHX files through GeoTools, then overwrites the modified DBF files with an exact DBF writer included in the Java source.

## Python implementation

### Location

```text
python/simplify_network.py
```

### Installation

A conda environment is recommended because GeoPandas depends on compiled GIS libraries:

```bash
conda create -n network-simplifier -c conda-forge python=3.11 geopandas shapely pandas pyshp
conda activate network-simplifier
```

Alternatively, with `pip`:

```bash
pip install geopandas shapely pandas pyshp
```

Note that the package is installed as `pyshp`, but imported in Python as:

```python
import shapefile
```

Do not run `pip install shapefile`; that is not the package name.

### Basic usage

From the repository root:

```bash
python python/simplify_network.py \
  --input-dir /path/to/input_shapefiles \
  --output-dir /path/to/output_shapefiles \
  --prefix iww
```

### Examples

Simplify inland waterway layers:

```bash
python python/simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_iww \
  --prefix iww \
  --on-conflict skip
```

Simplify rail layers interactively:

```bash
python python/simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_rail \
  --prefix rail \
  --on-conflict prompt
```

Simplify road layers and keep the smallest retained `NUM`:

```bash
python python/simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_road \
  --prefix road \
  --retain-id min-num
```

Run a network without connector layers:

```bash
python python/simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_road \
  --prefix road \
  --connectors ''
```

Use additional connector layers:

```bash
python python/simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_iww \
  --prefix iww \
  --connectors conl2,conl3,conl4
```

Dry run:

```bash
python python/simplify_network.py \
  --input-dir ./data \
  --output-dir ./dry_run \
  --prefix iww \
  --dry-run
```

## Java implementation

### Location

The Java implementation uses the standard Maven layout:

```text
src/main/java/edu/uclouvain/core/nodus/SimplifyNetwork.java
```

Do not move the Java source outside the Maven `src/main/java/...` tree unless you also change the Maven configuration.

### Requirements

- Java 17 or later
- Maven 3.8 or later
- GeoTools dependencies managed through Maven

### Build

From the repository root:

```bash
mvn -DskipTests package
```

This creates a shaded runnable JAR in `target/`:

```text
target/freight-network-simplifier-java-1.0.0.jar
```

Maven may also create an `original-...jar`. The non-`original` JAR is the shaded executable JAR and is the one normally used with `java -jar`.

### Basic usage

```bash
java -jar target/freight-network-simplifier-java-1.0.0.jar \
  --input-dir ./data \
  --output-dir ./simplified \
  --prefix iww \
  --on-conflict skip
```

### Networks without connector layers

Connector layers are optional by default. This works even if `road_conl2.shp` and `road_conl3.shp` do not exist:

```bash
java -jar target/freight-network-simplifier-java-1.0.0.jar \
  --input-dir ./data \
  --output-dir ./road_simplified \
  --prefix road
```

You can also explicitly say that there are no connector layers:

```bash
java -jar target/freight-network-simplifier-java-1.0.0.jar \
  --input-dir ./data \
  --output-dir ./road_simplified \
  --prefix road \
  --connectors none
```

or, on shells where empty strings are convenient:

```bash
java -jar target/freight-network-simplifier-java-1.0.0.jar \
  --input-dir ./data \
  --output-dir ./road_simplified \
  --prefix road \
  --connectors ""
```

### Requiring connector layers

To restore strict behavior and stop if a requested connector layer is missing:

```bash
java -jar target/freight-network-simplifier-java-1.0.0.jar \
  --input-dir ./data \
  --output-dir ./simplified \
  --prefix iww \
  --connectors conl2,conl3 \
  --require-connectors
```

### Dry run

```bash
java -jar target/freight-network-simplifier-java-1.0.0.jar \
  --input-dir ./data \
  --output-dir ./dry_run \
  --prefix iww \
  --dry-run
```

A dry run does not write simplified shapefiles. It writes the conflict report CSV.

## Common command-line options

Both implementations use the same main options:

| Option | Required | Default | Description |
|---|---:|---|---|
| `--input-dir` | yes | none | Directory containing the input shapefiles. |
| `--output-dir` | yes | none | Directory where the simplified shapefiles and conflict CSV will be written. |
| `--prefix` | yes | none | Layer prefix, for example `iww`, `rail`, or `road`. |
| `--connectors` | no | `conl2,conl3` | Comma-separated list of connector suffixes to use when present. Use `''`, `""`, or `none` depending on implementation/shell. |
| `--require-connectors` | no | disabled | Treat missing connector layers listed in `--connectors` as an error. |
| `--on-conflict` | no | `skip` | Conflict policy: `skip`, `prompt`, `keep-left`, or `keep-right`. |
| `--retain-id` | no | `left` | Which original `NUM` to keep: `left`, `right`, `min-num`, or `max-num`. |
| `--dry-run` | no | disabled | Report conflicts without writing simplified layers. |

## Output files

The output directory contains:

```text
<prefix>_polylines.shp/.shx/.dbf
<prefix>_points.shp/.shx/.dbf
<prefix>_conl2.*        # only if present in the input
<prefix>_conl3.*        # only if present in the input
<prefix>_merge_conflicts.csv
```

The target line layer and point layer are rewritten after simplification. Connector layers, when present, are copied unchanged so that the output directory remains a complete layer set.

## Processing summary

After running, the tools print a summary similar to:

```text
Simplification summary
  input_lines: 1641
  input_points: 1515
  output_lines: 1230
  output_points: 1104
  merges: 411
  auto_merges: 411
  conflict_merges: 0
  deleted_nodes: 411
  remaining_candidates: 202
  conflict_rows_written: 202
  conflict_csv: output_iww/iww_merge_conflicts.csv
  output_dir: output_iww
  connector_layers_requested: 2
  connector_layers_used: 2
  connector_layers_missing:
```

The exact values depend on the network and on the selected conflict policy.

## Notes and limitations

- The tools work on endpoint topology as defined by `NODE1` and `NODE2`, not by geometric intersection alone.
- Nodes with `Tranship != 0` are never deleted.
- Nodes touched by available connector layers are not removed unless the only two touching objects are both in the target polyline layer.
- Connector layers are optional. Missing connector layers are ignored by default; use `--require-connectors` if you want missing connector layers to stop the run.
- If two candidate polylines have different descriptive attributes, the default behavior is conservative: the merge is skipped and logged.
- The tools expect each target geometry to be line-like.
- Always keep a backup of the original shapefiles before running network simplification.

## License

This project’s own source code is distributed under the MIT License. See the `LICENSE` file for details.

The Java implementation depends on GeoTools, which is a separate third-party dependency with its own license. See `THIRD_PARTY_NOTICES.md` file.
