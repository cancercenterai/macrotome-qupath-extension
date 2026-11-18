# macrotome for QuPath

Tissue, pen and quality annotations of whole-slide images in [QuPath](https://qupath.github.io), made by the
[macrotome](https://github.com/cancercenterai/macrotome) SegFormer. It runs inside QuPath through Deep Java Library
(DJL), without Python.

This is a script for now; a QuPath extension with a menu command and the weights downloaded on demand will follow.

## Requirements

- QuPath 0.7 or later. The Deep Java Library extension that comes with it runs the model. On the first run it downloads
  the PyTorch engine (about 400 MB on Linux).
- A model file:
  - `segformer.torchscript.pt`: SegFormer (MiT-B2) in float32. It runs on the CPU or a GPU; use it on a Mac.
  - `segformer.torchscript-bf16.pt`: SegFormer in bfloat16, as the scores published with macrotome. It needs an
    NVIDIA GPU.
  - `segformer_b0.torchscript.pt` and `segformer_b0.torchscript-bf16.pt`: SegFormer fast (MiT-B0), about twice as fast
    on a CPU. Its scores are in the macrotome README.

  They are exported from the released weights (`macrotome-segformer-0.1`, `macrotome-segformer-fast-0.1`) and licensed
  [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/), like the weights.

## Use

In QuPath:

1. Open a slide.
2. Open Automate › Script editor, then open [`scripts/macrotome.groovy`](scripts/macrotome.groovy).
3. Set `model` near the top to the path of the model file.
4. Click Run.

The script adds three annotations, `tissue`, `pen` and `quality`, named after the model. Running it again replaces
them.

Without the user interface:

```bash
QuPath script -i slide.svs -a model=segformer.torchscript.pt -a geojson=slide.geojson macrotome.groovy
```

Other settings, also given as `-a key=value`:

- `device`: `cpu`, `gpu` or `mps`. By default the script uses the GPU when DJL finds one, otherwise the CPU; on a Mac
  that is the CPU. `mps` gives the same labels as the CPU on CMU-1-Small-Region, but on a MacBook Pro with 16 GB it
  runs out of memory on a full 2048 px tile, where one attention matrix takes 4 GB.
- `tile`: the tile side in px, by default the model's 2048, as `macrotome segment --tile`. Smaller tiles need less
  memory but change the result: on CMU-1, SegFormer fast's quality layer at 1024 px has Dice 0.92 against 2048 px.
- `threshold`: default 0.5.
- `baseMpp`: the µm/px of level 0, for slides that don't record it.
- `labels`: writes the label bits at 8 µm/px as a PNG (tissue 1, pen 2, quality 4).
- `image`: writes the image the model saw as a PNG.

Model times for CMU-1, which needs four 2048 px tiles, on the CPU:

| | SegFormer | SegFormer fast |
|---|---|---|
| 12-core server (24 threads) | 30 s | 14 s |
| MacBook Pro, M1 Pro | 160 s | |

On the server the Python package takes 13 s with SegFormer fast. On the Mac, PyTorch used little more than one core.

## How it matches the Python package

The script does what `macrotome segment` does:

- It reads the slide at 8 µm/px. It takes the coarsest pyramid level that is at least as fine, then area-averages it
  with OpenCV.
- It cuts the image into 2048 px tiles that overlap by 512 px, pads each tile with white to a multiple of 32, and
  blends the tiles with linear weights across the overlap.
- Pen takes precedence over tissue and quality.

Tile size, overlap, resolution and layer names come from the model file.

Results on the public OpenSlide test slides, compared with `macrotome segment` on the CPU:

| Slide | Input image | Dice (tissue / pen / quality) |
|---|---|---|
| CMU-1-Small-Region | identical | 1 / 1 / 1 |
| CMU-1 | mean difference 0.16 grey levels | 0.9998 / 1 / 0.991 |

On CMU-1 the input images differ because QuPath decodes the JPEG tiles with OpenSlide and the package uses tifffile.
Given the same image, the labels of the script and the package are identical.

On 46 slides of macrotome's held-out set, also compared with the package on the CPU:
- 44 slides: the input image is identical. The labels are identical too, except for one pen pixel at the threshold
  on one slide.
- 2 slides: their pyramid levels are stored as TIFF SubIFDs, which neither Bio-Formats nor OpenSlide reads. QuPath
  therefore sees only level 0, and the script area-averages it, while the package reads the stored 8 µm/px level.
  Tissue Dice is 0.992 and 0.998. Quality Dice is 0.70 and 0.95, because quality is the layer most sensitive to how
  the image was resampled.

Slides in vendor formats (SVS, NDPI, MRXS, SCN) and OME-TIFF store their pyramids in a form QuPath reads, so this
difference doesn't arise for them.

The annotations follow the pixel edges, so their area equals the pixel count of the layer. The package's GeoJSON
follows the pixel centres, so its polygons are 4 µm smaller on each side.

## License

The code is [Apache-2.0](LICENSE). The model weights are CC BY-NC-SA 4.0.
