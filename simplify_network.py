#!/usr/bin/env python3
"""
Simplify a node/arc freight network stored as ESRI shapefiles.

It merges two lines in <prefix>_polylines when they meet at a removable
node in <prefix>_points:
  - the node has Tranship == 0;
  - exactly two arcs touch the node across <prefix>_polylines and any
    available connector layers (for example <prefix>_conl2 and <prefix>_conl3);
  - both touching arcs are in <prefix>_polylines.

Connector layers are optional. If a requested connector shapefile is missing,
it is ignored by default. Use --require-connectors to make missing connector
layers an error.

For equal non-key attributes, the merge is automatic. For differing attributes,
choose one of these policies:
  --on-conflict skip        : do not merge, write the differences to CSV
  --on-conflict prompt      : ask interactively
  --on-conflict keep-left   : merge and keep attributes of the first row
  --on-conflict keep-right  : merge and keep attributes of the second row

Example:
  python simplify_network.py --input-dir Archive --output-dir simplified --prefix iww --on-conflict skip
"""

from __future__ import annotations

import argparse
import csv
import math
import shutil
from collections import defaultdict
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

import shapefile  # pyshp: used for exact DBF field widths/precision
import geopandas as gpd
import pandas as pd
from shapely.geometry import LineString, MultiLineString, mapping
from shapely.ops import linemerge


KEY_NAMES = {"num", "node1", "node2"}
GEOMETRY_COL = "geometry"


def ci_col(gdf: gpd.GeoDataFrame, wanted: str) -> str:
    """Return the real column name matching *wanted* case-insensitively."""
    lut = {c.lower(): c for c in gdf.columns}
    try:
        return lut[wanted.lower()]
    except KeyError as exc:
        raise KeyError(f"Column {wanted!r} not found. Available columns: {list(gdf.columns)}") from exc


def same_value(a: Any, b: Any) -> bool:
    """Compare DBF values, treating paired missing values as equal."""
    try:
        if pd.isna(a) and pd.isna(b):
            return True
    except TypeError:
        pass
    return a == b


def node_key(value: Any) -> int:
    """Normalize node ids read from DBF files."""
    if isinstance(value, float) and math.isnan(value):
        raise ValueError("Node id is NaN")
    return int(value)


def flatten_linestring(geom) -> LineString:
    """Return a LineString from a LineString/MultiLineString geometry."""
    if isinstance(geom, LineString):
        return geom
    if isinstance(geom, MultiLineString):
        merged = linemerge(geom)
        if isinstance(merged, LineString):
            return merged
    raise ValueError(f"Expected a LineString-like geometry, got {geom.geom_type!r}")


def orient_coords_by_nodes(row: pd.Series, node1_col: str, node2_col: str, from_node: int, to_node: int) -> List[Tuple[float, float]]:
    """Orient a line's coordinates according to its NODE1/NODE2 attributes."""
    n1 = node_key(row[node1_col])
    n2 = node_key(row[node2_col])
    coords = list(flatten_linestring(row.geometry).coords)

    if n1 == from_node and n2 == to_node:
        return coords
    if n1 == to_node and n2 == from_node:
        return list(reversed(coords))

    raise ValueError(
        f"Line {row.get('NUM', row.name)} does not connect expected nodes "
        f"{from_node} -> {to_node}; row has {n1} -> {n2}"
    )


def combine_lines(
    row_a: pd.Series,
    row_b: pd.Series,
    middle_node: int,
    node1_col: str,
    node2_col: str,
) -> Tuple[LineString, int, int]:
    """Return merged geometry and its new NODE1/NODE2 values."""
    a_n1, a_n2 = node_key(row_a[node1_col]), node_key(row_a[node2_col])
    b_n1, b_n2 = node_key(row_b[node1_col]), node_key(row_b[node2_col])

    a_outer = a_n2 if a_n1 == middle_node else a_n1
    b_outer = b_n2 if b_n1 == middle_node else b_n1

    # Geometry direction: a_outer -> middle_node -> b_outer.
    coords_a = orient_coords_by_nodes(row_a, node1_col, node2_col, a_outer, middle_node)
    coords_b = orient_coords_by_nodes(row_b, node1_col, node2_col, middle_node, b_outer)

    # Do not duplicate the middle-node coordinate.
    merged_coords = coords_a[:-1] + coords_b
    return LineString(merged_coords), a_outer, b_outer


def build_incidence(
    lines: gpd.GeoDataFrame,
    connector_layers: Sequence[gpd.GeoDataFrame],
    node1_col: str,
    node2_col: str,
) -> Dict[int, List[Tuple[str, int]]]:
    """Build endpoint incidence for A plus zero or more connector layers."""
    incidence: Dict[int, List[Tuple[str, int]]] = defaultdict(list)

    for idx, row in lines.iterrows():
        for col in (node1_col, node2_col):
            incidence[node_key(row[col])].append(("A", idx))

    for layer_no, con in enumerate(connector_layers, start=1):
        c_node1 = ci_col(con, "node1")
        c_node2 = ci_col(con, "node2")
        label = f"C{layer_no}"
        for idx, row in con.iterrows():
            for col in (c_node1, c_node2):
                incidence[node_key(row[col])].append((label, idx))

    return incidence


def candidate_pairs(
    lines: gpd.GeoDataFrame,
    connector_layers: Sequence[gpd.GeoDataFrame],
    points: gpd.GeoDataFrame,
    node1_col: str,
    node2_col: str,
    point_num_col: str,
    tranship_col: str,
) -> List[Tuple[int, int, int]]:
    """List candidate merges as tuples: (middle_node, line_index_1, line_index_2)."""
    tranship_by_node = {node_key(row[point_num_col]): row[tranship_col] for _, row in points.iterrows()}
    incidence = build_incidence(lines, connector_layers, node1_col, node2_col)

    pairs: List[Tuple[int, int, int]] = []
    for node, touching in incidence.items():
        if node not in tranship_by_node:
            continue
        if tranship_by_node[node] != 0:
            continue
        if len(touching) != 2:
            continue
        if touching[0][0] != "A" or touching[1][0] != "A":
            continue
        i, j = touching[0][1], touching[1][1]
        if i != j:
            pairs.append((node, i, j))
    return pairs


def diff_z_attributes(row_a: pd.Series, row_b: pd.Series, z_cols: Sequence[str]) -> List[Tuple[str, Any, Any]]:
    diffs = []
    for col in z_cols:
        if not same_value(row_a[col], row_b[col]):
            diffs.append((col, row_a[col], row_b[col]))
    return diffs


def choose_conflict_action(
    policy: str,
    num_a: Any,
    num_b: Any,
    middle_node: int,
    diffs: List[Tuple[str, Any, Any]],
) -> Optional[str]:
    """
    Return 'left', 'right', or None.
    'left' means keep Z attributes from the first line, 'right' from the second.
    """
    if not diffs:
        return "left"
    if policy == "skip":
        return None
    if policy == "keep-left":
        return "left"
    if policy == "keep-right":
        return "right"
    if policy != "prompt":
        raise ValueError(policy)

    print("\nAttribute conflict at node", middle_node)
    print(f"  line 1 NUM={num_a}")
    print(f"  line 2 NUM={num_b}")
    for col, left, right in diffs:
        print(f"  {col}: {left!r}  <>  {right!r}")
    merge = input("Merge these two lines? [y/N] ").strip().lower()
    if merge not in {"y", "yes"}:
        return None
    keep = input("Keep attributes from line [1/2]? ").strip()
    return "right" if keep == "2" else "left"


def copy_shapefile_sidecars(input_dir: Path, output_dir: Path, stem: str) -> None:
    """Copy a shapefile dataset's files if it was not rewritten."""
    for p in input_dir.glob(stem + ".*"):
        shutil.copy2(p, output_dir / p.name)


def remove_shapefile_sidecars(output_dir: Path, stem: str) -> None:
    """Remove an existing shapefile dataset before rewriting it."""
    for p in output_dir.glob(stem + ".*"):
        p.unlink()


def normalize_dbf_value(value: Any, fiona_type: str) -> Any:
    """Return a Python scalar compatible with the DBF type declared in the source schema."""
    try:
        if pd.isna(value):
            return None
    except TypeError:
        pass

    base_type = fiona_type.split(":", 1)[0].lower()
    if base_type.startswith("int"):
        return int(value)
    if base_type.startswith("float"):
        return float(value)
    if base_type.startswith("str"):
        return str(value)
    if base_type.startswith("date"):
        return value
    return value


def normalize_dbf_field_value(value: Any, field_type: str, decimal: int) -> Any:
    """Normalize a pandas/GeoPandas value for pyshp while preserving the source DBF field type."""
    try:
        if pd.isna(value):
            return None
    except TypeError:
        pass

    ft = field_type.upper()
    if ft == "N":
        if decimal == 0:
            return int(value)
        return float(value)
    if ft == "F":
        return float(value)
    if ft == "C":
        return str(value)
    if ft == "L":
        if isinstance(value, str):
            return value.strip().lower() in {"true", "t", "yes", "y", "1"}
        return bool(value)
    # Dates are accepted by pyshp as date objects or YYYYMMDD-like strings.
    return value


def row_record_for_pyshp(row: pd.Series, dbf_fields: Sequence[Sequence[Any]]) -> List[Any]:
    """Build a DBF record in the exact source field order."""
    row_lookup = {str(c).lower(): c for c in row.index}
    record: List[Any] = []
    for field in dbf_fields:
        field_name, field_type, size, decimal = field[:4]
        row_col = field_name if field_name in row.index else row_lookup.get(str(field_name).lower())
        if row_col is None:
            raise KeyError(f"Field {field_name!r} from the source DBF is missing in the GeoDataFrame")
        record.append(normalize_dbf_field_value(row[row_col], field_type, int(decimal or 0)))
    return record


def write_geometry_for_pyshp(writer: shapefile.Writer, geom, shape_type: int) -> None:
    """Write a shapely geometry to pyshp using the original shapefile geometry type."""
    if geom is None or geom.is_empty:
        writer.null()
        return

    if shape_type in {shapefile.POINT, shapefile.POINTM, shapefile.POINTZ}:
        coords = list(geom.coords)[0]
        x, y = coords[0], coords[1]
        if shape_type == shapefile.POINTZ:
            z = coords[2] if len(coords) > 2 else 0
            writer.pointz(x, y, z)
        elif shape_type == shapefile.POINTM:
            writer.pointm(x, y)
        else:
            writer.point(x, y)
        return

    if shape_type in {shapefile.POLYLINE, shapefile.POLYLINEM, shapefile.POLYLINEZ}:
        if geom.geom_type == "LineString":
            parts = [list(geom.coords)]
        elif geom.geom_type == "MultiLineString":
            parts = [list(part.coords) for part in geom.geoms]
        else:
            raise ValueError(f"Cannot write geometry type {geom.geom_type!r} as a polyline")

        if shape_type == shapefile.POLYLINEZ:
            parts_z = [[tuple(c) if len(c) >= 3 else (c[0], c[1], 0) for c in part] for part in parts]
            writer.linez(parts_z)
        elif shape_type == shapefile.POLYLINEM:
            writer.linem(parts)
        else:
            writer.line(parts)
        return

    if shape_type in {shapefile.POLYGON, shapefile.POLYGONM, shapefile.POLYGONZ}:
        # Included for completeness if the same writer is reused elsewhere.
        if geom.geom_type == "Polygon":
            parts = [list(geom.exterior.coords)] + [list(ring.coords) for ring in geom.interiors]
        elif geom.geom_type == "MultiPolygon":
            parts = []
            for poly in geom.geoms:
                parts.append(list(poly.exterior.coords))
                parts.extend(list(ring.coords) for ring in poly.interiors)
        else:
            raise ValueError(f"Cannot write geometry type {geom.geom_type!r} as a polygon")

        if shape_type == shapefile.POLYGONZ:
            parts_z = [[tuple(c) if len(c) >= 3 else (c[0], c[1], 0) for c in part] for part in parts]
            writer.polyz(parts_z)
        elif shape_type == shapefile.POLYGONM:
            writer.polym(parts)
        else:
            writer.poly(parts)
        return

    raise ValueError(f"Unsupported shapefile geometry type code: {shape_type}")


def dbf_field_signature(shp_path: Path) -> List[Tuple[str, str, int, int]]:
    """Return (name, type, width, decimals) for each DBF field."""
    with shapefile.Reader(str(shp_path)) as reader:
        return [(f[0], f[1], int(f[2]), int(f[3])) for f in reader.fields[1:]]


def write_gdf_like_source_schema(gdf: gpd.GeoDataFrame, source_path: Path, output_path: Path) -> None:
    """
    Write *gdf* as a shapefile using the exact DBF header of *source_path*.

    This intentionally uses pyshp instead of Fiona/GDAL for writing the output DBF.
    Some GDAL/Fiona combinations silently widen integer fields to N,18,0 even when
    passed an int:10 schema. pyshp writes the field descriptors explicitly, so fields
    such as NUM/NODE1/NODE2 stay N,10,0.
    """
    stem = output_path.stem
    remove_shapefile_sidecars(output_path.parent, stem)

    with shapefile.Reader(str(source_path)) as src_reader:
        source_shape_type = src_reader.shapeType
        source_fields = [field[:] for field in src_reader.fields[1:]]

    base_path = str(output_path.with_suffix(""))
    writer = shapefile.Writer(base_path, shapeType=source_shape_type)
    writer.autoBalance = 1

    for field_name, field_type, size, decimal in source_fields:
        writer.field(field_name, field_type, size=int(size), decimal=int(decimal or 0))

    geom_col = gdf.geometry.name
    for _, row in gdf.iterrows():
        write_geometry_for_pyshp(writer, row[geom_col], source_shape_type)
        writer.record(*row_record_for_pyshp(row, source_fields))

    writer.close()

    # Copy the source projection/codepage sidecars when present.
    for suffix in [".prj", ".cpg"]:
        src_sidecar = source_path.with_suffix(suffix)
        out_sidecar = output_path.with_suffix(suffix)
        if src_sidecar.exists():
            shutil.copy2(src_sidecar, out_sidecar)

    # Hard verification: fail loudly if the output DBF descriptors do not match exactly.
    src_signature = dbf_field_signature(source_path)
    out_signature = dbf_field_signature(output_path)
    if src_signature != out_signature:
        raise RuntimeError(
            "Output DBF schema does not match the source DBF schema.\n"
            f"Source: {src_signature}\n"
            f"Output: {out_signature}"
        )

def simplify_network(
    input_dir: Path,
    output_dir: Path,
    prefix: str,
    connector_suffixes: Sequence[str],
    on_conflict: str = "skip",
    retain_id: str = "left",
    dry_run: bool = False,
    require_connectors: bool = False,
) -> Dict[str, Any]:
    output_dir.mkdir(parents=True, exist_ok=True)

    a_path = input_dir / f"{prefix}_polylines.shp"
    b_path = input_dir / f"{prefix}_points.shp"
    requested_connector_paths = [input_dir / f"{prefix}_{suffix}.shp" for suffix in connector_suffixes]

    # The main line and point layers are required. Connector layers are optional
    # by default, because some network datasets have no <prefix>_conl* layers.
    missing_required = [str(p) for p in [a_path, b_path] if not p.exists()]
    if missing_required:
        raise FileNotFoundError("Missing required shapefiles: " + ", ".join(missing_required))

    existing_connector_paths = [p for p in requested_connector_paths if p.exists()]
    missing_connector_paths = [p for p in requested_connector_paths if not p.exists()]
    if require_connectors and missing_connector_paths:
        raise FileNotFoundError(
            "Missing connector shapefiles: " + ", ".join(str(p) for p in missing_connector_paths)
        )

    lines = gpd.read_file(a_path)
    points = gpd.read_file(b_path)
    connectors = [gpd.read_file(path) for path in existing_connector_paths]

    num_col = ci_col(lines, "num")
    node1_col = ci_col(lines, "node1")
    node2_col = ci_col(lines, "node2")
    point_num_col = ci_col(points, "num")
    tranship_col = ci_col(points, "tranship")

    z_cols = [
        c for c in lines.columns
        if c != lines.geometry.name and c.lower() not in KEY_NAMES
    ]

    conflict_log: List[Dict[str, Any]] = []
    skipped_keys = set()
    merges = 0
    auto_merges = 0
    conflict_merges = 0
    deleted_nodes = set()

    while True:
        pairs = candidate_pairs(lines, connectors, points, node1_col, node2_col, point_num_col, tranship_col)
        did_merge = False
        touched_rows = set()

        for middle_node, i, j in pairs:
            # A line can be merged only once per pass. Recompute candidates after each pass
            # so long chains are collapsed safely without stale incidences.
            if i in touched_rows or j in touched_rows:
                continue
            if i not in lines.index or j not in lines.index:
                continue

            row_i = lines.loc[i]
            row_j = lines.loc[j]
            num_i = row_i[num_col]
            num_j = row_j[num_col]
            skip_key = (middle_node, tuple(sorted((int(num_i), int(num_j)))))
            if skip_key in skipped_keys:
                continue

            diffs = diff_z_attributes(row_i, row_j, z_cols)
            if dry_run:
                if diffs:
                    for col, left, right in diffs:
                        conflict_log.append({
                            "middle_node": middle_node,
                            "num_left": num_i,
                            "num_right": num_j,
                            "attribute": col,
                            "left_value": left,
                            "right_value": right,
                        })
                continue

            attr_choice = choose_conflict_action(on_conflict, num_i, num_j, middle_node, diffs)
            if attr_choice is None:
                skipped_keys.add(skip_key)
                for col, left, right in diffs:
                    conflict_log.append({
                        "middle_node": middle_node,
                        "num_left": num_i,
                        "num_right": num_j,
                        "attribute": col,
                        "left_value": left,
                        "right_value": right,
                    })
                continue

            try:
                new_geom, new_node1, new_node2 = combine_lines(row_i, row_j, middle_node, node1_col, node2_col)
            except Exception as exc:
                skipped_keys.add(skip_key)
                conflict_log.append({
                    "middle_node": middle_node,
                    "num_left": num_i,
                    "num_right": num_j,
                    "attribute": "__geometry_error__",
                    "left_value": "",
                    "right_value": str(exc),
                })
                continue

            if retain_id == "left":
                keep_idx, drop_idx = i, j
            elif retain_id == "right":
                keep_idx, drop_idx = j, i
            elif retain_id == "min-num":
                keep_idx, drop_idx = (i, j) if int(num_i) <= int(num_j) else (j, i)
            elif retain_id == "max-num":
                keep_idx, drop_idx = (i, j) if int(num_i) >= int(num_j) else (j, i)
            else:
                raise ValueError(retain_id)

            attr_source = row_i if attr_choice == "left" else row_j
            kept_num = lines.at[keep_idx, num_col]

            # Update retained row. Start from the selected attribute source so all Z attributes match the user's choice.
            for col in z_cols:
                lines.at[keep_idx, col] = attr_source[col]
            lines.at[keep_idx, num_col] = kept_num
            lines.at[keep_idx, node1_col] = new_node1
            lines.at[keep_idx, node2_col] = new_node2
            lines.at[keep_idx, lines.geometry.name] = new_geom

            lines = lines.drop(index=drop_idx)
            points = points[points[point_num_col].map(node_key) != middle_node]
            deleted_nodes.add(middle_node)

            touched_rows.add(i)
            touched_rows.add(j)
            merges += 1
            if diffs:
                conflict_merges += 1
            else:
                auto_merges += 1
            did_merge = True

        if dry_run or not did_merge:
            break

    if dry_run:
        remaining_candidates = candidate_pairs(lines, connectors, points, node1_col, node2_col, point_num_col, tranship_col)
    else:
        remaining_candidates = candidate_pairs(lines, connectors, points, node1_col, node2_col, point_num_col, tranship_col)

    if not dry_run:
        # Write simplified A and B with the exact original DBF schema.
        write_gdf_like_source_schema(lines, a_path, output_dir / f"{prefix}_polylines.shp")
        write_gdf_like_source_schema(points, b_path, output_dir / f"{prefix}_points.shp")

        # Copy available connector layers unchanged, so the output folder remains a complete
        # layer set when connector layers exist. Missing connectors are simply absent.
        for path in existing_connector_paths:
            copy_shapefile_sidecars(input_dir, output_dir, path.stem)

    conflict_csv = output_dir / f"{prefix}_merge_conflicts.csv"
    with conflict_csv.open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(
            f,
            fieldnames=["middle_node", "num_left", "num_right", "attribute", "left_value", "right_value"],
        )
        writer.writeheader()
        writer.writerows(conflict_log)

    return {
        "input_lines": int(len(gpd.read_file(a_path))),
        "input_points": int(len(gpd.read_file(b_path))),
        "output_lines": int(len(lines)),
        "output_points": int(len(points)),
        "merges": merges,
        "auto_merges": auto_merges,
        "conflict_merges": conflict_merges,
        "deleted_nodes": len(deleted_nodes),
        "remaining_candidates": len(remaining_candidates),
        "conflict_rows_written": len(conflict_log),
        "conflict_csv": str(conflict_csv),
        "output_dir": str(output_dir),
        "connector_layers_requested": [p.stem for p in requested_connector_paths],
        "connector_layers_used": [p.stem for p in existing_connector_paths],
        "connector_layers_missing": [p.stem for p in missing_connector_paths],
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Simplify polyline/node shapefile networks by removing transit nodes.")
    parser.add_argument("--input-dir", required=True, type=Path, help="Directory containing <prefix>_polylines.shp etc.")
    parser.add_argument("--output-dir", required=True, type=Path, help="Directory where simplified shapefiles will be written.")
    parser.add_argument("--prefix", required=True, help="Layer prefix, for example iww, rail, or road.")
    parser.add_argument(
        "--connectors",
        default="conl2,conl3",
        help=(
            "Comma-separated connector suffixes to use when present. "
            "Default: conl2,conl3. Missing connector layers are ignored unless "
            "--require-connectors is set. Use --connectors '' for no connectors."
        ),
    )
    parser.add_argument(
        "--require-connectors",
        action="store_true",
        help="Treat missing connector layers listed in --connectors as an error.",
    )
    parser.add_argument(
        "--on-conflict",
        choices=["skip", "prompt", "keep-left", "keep-right"],
        default="skip",
        help="What to do when Z attributes differ. Default: skip and log.",
    )
    parser.add_argument(
        "--retain-id",
        choices=["left", "right", "min-num", "max-num"],
        default="left",
        help="Which pre-merge NUM to keep in the merged object. Default: left.",
    )
    parser.add_argument("--dry-run", action="store_true", help="Report candidates/conflicts without writing simplified layers.")

    args = parser.parse_args()
    suffixes = [s.strip() for s in args.connectors.split(",") if s.strip()]
    stats = simplify_network(
        input_dir=args.input_dir,
        output_dir=args.output_dir,
        prefix=args.prefix,
        connector_suffixes=suffixes,
        on_conflict=args.on_conflict,
        retain_id=args.retain_id,
        dry_run=args.dry_run,
        require_connectors=args.require_connectors,
    )

    print("Simplification summary")
    for key, value in stats.items():
        print(f"  {key}: {value}")


if __name__ == "__main__":
    main()
