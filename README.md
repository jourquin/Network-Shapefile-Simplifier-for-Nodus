# Network Shapefile Simplifier for Nodus

A Python command-line tool for simplifying [Nodus](https://nodus.uclouvain.be) compatible digitized freight transport networks stored as ESRI Shapefiles.

The script removes unnecessary intermediate transit nodes from a network and merges the two connected polyline objects when the merge is topologically safe. It was designed for ETISPlus Nodus compatible freight network layer sets such as `iww_*`, `rail_*`, and `road_*`, but it can be reused for any layer set that follows the same naming and attribute conventions.

## What the script does

The tool simplifies a target polyline layer:

```text
<prefix>_polylines.shp
```

using a point/node layer:

```text
<prefix>_points.shp
```

and, when they exist, one or more optional connector layers. By default the script looks for:

```text
<prefix>_conl2.shp
<prefix>_conl3.shp
```

If these connector layers are not present, the script continues and simplifies the network using only `<prefix>_polylines` and `<prefix>_points`.

A merge is attempted only when two target polylines meet at a removable transit node.

A node is removable when:

1. its `Tranship` attribute is `0`;
2. exactly two polyline endpoints touch that node when considering both the target layer and any available connector layers;
3. both touching objects are in `<prefix>_polylines`, not in a connector layer;
4. the two target polylines can be geometrically merged while preserving the visual path of the original two objects.

When a merge is performed:

- the two line geometries are concatenated into a single `LineString`;
- one of the original `NUM` identifiers is retained;
- `NODE1` and `NODE2` are updated to the new start and end nodes;
- the dropped polyline is removed;
- the intermediate node is removed from `<prefix>_points`;
- the process is repeated until no more eligible nodes can be removed.

## Attribute conflict handling

The fields `NUM`, `NODE1`, `NODE2`, and geometry are treated as key/network fields. All other fields in `<prefix>_polylines` are treated as descriptive attributes.

Before merging two polylines, the script compares all descriptive attributes:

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

The output shapefiles preserve the original DBF field descriptors of the simplified layers.

This is important because some GIS writers, especially through Fiona/GDAL, may silently widen integer fields. For example, a source field such as:

```text
NUM,N,10,0
```

may otherwise become:

```text
NUM,N,18,0
```

To avoid this, the script uses `pyshp` for writing the final shapefile records and explicitly copies the source DBF field names, field order, types, widths, and decimal precision.

The script verifies the output DBF structure after writing and raises an error if it does not match the original schema.

## Input layer requirements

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

The same convention can be used for other prefixes, for example:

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

## Installation

A conda environment is recommended because GeoPandas depends on compiled GIS libraries.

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

## Basic usage

```bash
python simplify_network.py \
  --input-dir /path/to/input_shapefiles \
  --output-dir /path/to/output_shapefiles \
  --prefix iww
```

This looks for the default connector layers:

```text
conl2,conl3
```

When one or both of them are missing, they are ignored. The default conflict policy is:

```text
skip
```

## Examples

### Simplify inland waterway layers

```bash
python simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_iww \
  --prefix iww \
  --on-conflict skip
```

### Simplify rail layers interactively

```bash
python simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_rail \
  --prefix rail \
  --on-conflict prompt
```

### Simplify road layers and keep the smallest retained `NUM`

```bash
python simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_road \
  --prefix road \
  --retain-id min-num
```

### Run a network without connector layers

If the input directory contains only `<prefix>_polylines` and `<prefix>_points`, the default command works because missing connector layers are ignored:

```bash
python simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_iww \
  --prefix iww
```

You can also explicitly disable connector lookup:

```bash
python simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_iww \
  --prefix iww \
  --connectors ''
```

### Use additional connector layers

```bash
python simplify_network.py \
  --input-dir ./data \
  --output-dir ./output_iww \
  --prefix iww \
  --connectors conl2,conl3,conl4
```

Only connector shapefiles that actually exist are loaded, unless `--require-connectors` is used.

### Dry run

Use `--dry-run` to inspect candidates and conflicts without writing simplified shapefiles:

```bash
python simplify_network.py \
  --input-dir ./data \
  --output-dir ./dry_run \
  --prefix iww \
  --dry-run
```

A conflict CSV is still written to the output directory.

## Command-line options

| Option | Required | Default | Description |
|---|---:|---|---|
| `--input-dir` | yes | none | Directory containing the input shapefiles. |
| `--output-dir` | yes | none | Directory where the simplified shapefiles and conflict CSV will be written. |
| `--prefix` | yes | none | Layer prefix, for example `iww`, `rail`, or `road`. |
| `--connectors` | no | `conl2,conl3` | Comma-separated list of connector suffixes to use when present. Use `--connectors ''` for no connectors. |
| `--require-connectors` | no | disabled | Treat missing connector layers listed in `--connectors` as an error. |
| `--on-conflict` | no | `skip` | Conflict policy: `skip`, `prompt`, `keep-left`, or `keep-right`. |
| `--retain-id` | no | `left` | Which original `NUM` to keep: `left`, `right`, `min-num`, or `max-num`. |
| `--dry-run` | no | disabled | Report candidates/conflicts without writing simplified layers. |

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

After running, the script prints a summary similar to:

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
  connector_layers_requested: ['iww_conl2', 'iww_conl3']
  connector_layers_used: ['iww_conl2', 'iww_conl3']
  connector_layers_missing: []
```

The exact values depend on the network and on the selected conflict policy.

## Notes and limitations

- The tool works on endpoint topology as defined by `NODE1` and `NODE2`, not by geometric intersection alone.
- Nodes with `Tranship != 0` are never deleted.
- Nodes touched by available connector layers are not removed unless the only two touching objects are both in the target polyline layer.
- Connector layers are optional. Missing connector layers are ignored by default; use `--require-connectors` if you want missing connector layers to stop the run.
- If two candidate polylines have different descriptive attributes, the default behavior is conservative: the merge is skipped and logged.
- The script expects each target geometry to be line-like. It can read `LineString` and mergeable `MultiLineString` geometries.
- Always keep a backup of the original shapefiles before running network simplification.


## License

This project is distributed under the MIT License. See the `LICENSE` file for details.
