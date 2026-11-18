# macrotome for QuPath

Tissue, pen and quality annotations of whole-slide images in [QuPath](https://qupath.github.io), made by the
[macrotome](https://github.com/cancercenterai/macrotome) SegFormer. It runs inside QuPath through Deep Java Library
(DJL), without Python.

This is a script for now; a QuPath extension with a menu command and the weights downloaded on demand will follow.

## Requirements

- QuPath 0.7 or later. The Deep Java Library extension that comes with it runs the model. On the first run it downloads
  the PyTorch engine: about 400 MB on Linux, 5.5 GB for an NVIDIA GPU (see [NVIDIA GPU on Linux](#nvidia-gpu-on-linux)).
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
  that is the CPU. On a Mac with 16 GB, `mps` runs out of memory with 2048 px tiles: there PyTorch builds the whole
  attention matrix of the first stage, 4 GB. With `tile=1024` it is 4–7× faster than the CPU, but see `tile`.
- `tile`: the tile side in px, by default the model's 2048, as `macrotome segment --tile`. Smaller tiles need less
  memory but change the result: on CMU-1, the quality layer at 1024 px has Dice 0.75 against 2048 px with SegFormer
  and 0.92 with SegFormer fast.
- `threshold`: default 0.5.
- `baseMpp`: the µm/px of level 0, for slides that don't record it.
- `labels`: writes the label bits at 8 µm/px as a PNG (tissue 1, pen 2, quality 4).
- `image`: writes the image the model saw as a PNG.

Model times for CMU-1, which needs four 2048 px tiles:

| | SegFormer | SegFormer fast |
|---|---|---|
| 12-core server (24 threads), CPU | 30 s | 14 s |
| MacBook Pro, M1 Pro, 16 GB, CPU | 41 s | 20 s |
| Same Mac, GPU (`mps`) with `tile=1024` | 6.5 s | 4 s |
| Server's NVIDIA RTX 3090 (`gpu`), bf16 files | 2 s | 2 s |

The Python package takes about as long on the CPU: 13 s with SegFormer fast on the server, and 47 s and 24 s on the Mac
with torch 2.7.1, the version DJL uses. On the RTX 3090 it takes 0.8 s and 0.6 s.

On a Mac, turn App Nap off for QuPath, then restart QuPath:

```bash
defaults write qupath NSAppSleepDisabled -bool YES
```

Otherwise macOS gives QuPath background priority within a minute when it runs without a visible window, headless or
hidden. SegFormer then took 100 s on CMU-1 with the window hidden and 155–511 s headless, instead of 41 s.

### NVIDIA GPU on Linux

DJL downloads its CUDA build of PyTorch into `~/.djl.ai/pytorch` on the first GPU run. On a machine without InfiniBand
drivers it then fails with `libmlx5.so.1: cannot open shared object file`. The library that needs it,
`libcufile_rdma`, is for NVIDIA GPUDirect Storage, which the model doesn't use. Delete it, then run again:

```bash
rm ~/.djl.ai/pytorch/2.7.1-cu128-linux-x86_64/libcufile_rdma-*.so.1
```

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

On a Mac, on the CPU or on the GPU with `tile=1024`, the labels differ from those on Linux by at most 9 pixels per
slide.

On an NVIDIA GPU with the bf16 files, compared with the package on the same GPU, CMU-1 has Dice 0.9998 for tissue and
0.993 for quality with SegFormer, and 0.9997 and 0.987 with SegFormer fast. The package's own GPU and CPU runs differ
about as much: quality Dice 0.987 and 0.994.

On 46 slides of macrotome's held-out set, also compared with the package on the CPU:
- 44 slides: the input image is identical. The labels are identical too, except for one pen pixel at the threshold
  on one slide.
- 2 slides: their pyramid levels are stored as SubIFDs of a plain TIFF, which neither Bio-Formats nor OpenSlide reads
  (Bio-Formats reads them in an OME-TIFF). QuPath
  therefore sees only level 0, and the script area-averages it, while the package reads the stored 8 µm/px level.
  Tissue Dice is 0.992 and 0.998. Quality Dice is 0.70 and 0.95, because quality is the layer most sensitive to how
  the image was resampled.

Other formats, with SegFormer fast on the CPU (none of these slides has pen):

| Slide | QuPath reads it with | Input image | Dice (tissue / quality) |
|---|---|---|---|
| CMU-1.ndpi | OpenSlide | identical | 1 / 1 |
| CMU-1 written as OME-TIFF with tifffile | Bio-Formats | identical | 1 / 1 |
| Leica-1.scn | OpenSlide, or Bio-Formats | identical | 1 / 1 |
| CMU-1.mrxs | OpenSlide | 0.3% of pixels differ | 0.9998 / no quality |
| CMU-1-Small-Region as a TIFF without µm/px, with `baseMpp` | OpenSlide | identical | 1 / no quality |

- MRXS and SCN: QuPath shows only the scanned area, while the package reads the whole slide, with the unscanned parts
  white. The table compares the same area. Compared with the package's whole-slide run, whose tiles fall elsewhere,
  tissue Dice is 0.996 for MRXS and 0.995 for SCN.
- MRXS: the input images differ along the seams between the scanner's tiles, which OpenSlide draws slightly
  differently depending on the region read.
- SCN files also hold a photo of the whole slide, the macro image, and `QuPath script -i` opens it because it comes
  first. Open the scan with `-e "[--classname,OpenslideServerBuilder]"` or
  `-e "[--classname,BioFormatsServerBuilder,--series,1]"`, and in QuPath's window open the scan, not the macro image.
  The script warns when the image is coarser than 8 µm/px.
- NDPI pixels are not square (0.4564 × 0.4551 µm on CMU-1). The script, like the package, takes the pixel width.

The annotations follow the pixel edges, so their area equals the pixel count of the layer. The package's GeoJSON
follows the pixel centres, so its polygons are 4 µm smaller on each side.

## License

The code is [Apache-2.0](LICENSE). The model weights are CC BY-NC-SA 4.0.
