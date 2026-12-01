# macrotome for QuPath

Tissue, pen and quality annotations of whole-slide images in [QuPath](https://qupath.github.io), made by the
[macrotome](https://github.com/cancercenterai/macrotome) SegFormer. It runs inside QuPath through Deep Java Library
(DJL), without Python.

It comes as a QuPath extension, with a menu command, and as a single script for QuPath without the extension. Both
give the same annotations.

## Requirements

- QuPath 0.7 or later. The Deep Java Library extension that comes with it runs the model. On the first run it downloads
  the PyTorch engine: about 400 MB on Linux, 5.5 GB for an NVIDIA GPU (see [NVIDIA GPU on Linux](#nvidia-gpu-on-linux)).
- A model. The extension downloads it on first use; the script needs the file, from the same place:
  - `segformer.torchscript.pt`: SegFormer (MiT-B2) in float32. It runs on the CPU or a GPU; use it on a Mac.
  - `segformer.torchscript-bf16.pt`: SegFormer in bfloat16, as the scores published with macrotome. It needs an
    NVIDIA GPU.
  - `segformer_b0.torchscript.pt` and `segformer_b0.torchscript-bf16.pt`: SegFormer fast (MiT-B0), about twice as fast
    on a CPU. Its scores are in the macrotome README.

  They are exported from the released weights (`macrotome-segformer-0.2`, `macrotome-segformer-fast-0.1`), kept next to
  them in the Hugging Face repositories
  [`CancerCenterAI/macrotome-segformer`](https://huggingface.co/CancerCenterAI/macrotome-segformer) and
  [`CancerCenterAI/macrotome-segformer-fast`](https://huggingface.co/CancerCenterAI/macrotome-segformer-fast), and
  licensed [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/), like the weights.

## The extension

Download `qupath-extension-macrotome-<version>.jar` from the
[releases](https://github.com/cancercenterai/macrotome-qupath-extension/releases), drag it onto QuPath's window, then
restart QuPath.

1. Open a slide.
2. Choose Extensions › macrotome › Segment tissue, pen and quality.
3. Choose the model, and if you like the device, tile size and threshold (see [Settings](#settings)).
4. Click Run.

It adds three annotations, `tissue`, `pen` and `quality`, named after the model. Running it again replaces them. The
dialog remembers its settings.

SegFormer (100 MB) and SegFormer fast (15 MB) are downloaded on first use into `macrotome/models` in QuPath's user
folder, and checked against the SHA-256 recorded in the extension. On an NVIDIA GPU the extension takes the bfloat16
file, as the published scores; on the CPU and Apple's GPU the float32 one. Other file… runs a model file of your own.
`MACROTOME_MODEL_URL`, for example `https://mirror.example/{repo}/{file}`, downloads from elsewhere, and `HF_TOKEN` is
sent to Hugging Face for repositories that are not public.

Each run is recorded in the image's Workflow tab, so Create script there turns it into a script that you can run for
a whole project. From a script, with or without QuPath's window:

```groovy
qupath.ext.macrotome.Macrotome.builder()
        .model('segformer')
        .build()
        .segment(getCurrentImageData())
```

`model` is `segformer`, `segformer-fast` or the path of a model file. The builder also takes `.device('cpu')`,
`.precision('float32')`, `.tile(1024)`, `.threshold(0.5)` and `.baseMpp(0.25)`. `segment` returns the
labels and the image the model saw; `writeLabels(path)` and `writeImage(path)` save them as PNG.

To build the jar, with JDK 25:

```bash
./gradlew build
```

It is written to `build/libs`.

## The script

[`scripts/macrotome.groovy`](scripts/macrotome.groovy) does the same without the extension:

1. Open a slide.
2. Open Automate › Script editor, then open the script.
3. Set `model` near the top to the path of the model file.
4. Click Run.

Without the user interface:

```bash
QuPath script -i slide.svs -a model=segformer.torchscript.pt -a geojson=slide.geojson macrotome.groovy
```

Besides the settings below, it takes `geojson`, `labels` (the label bits at 8 µm/px as a PNG: tissue 1, pen 2,
quality 4) and `image` (the image the model saw, as a PNG).

## Settings

Given as `-a key=value` to the script, or in the extension's dialog:

- `device`: `cpu`, `gpu` or `mps`. By default the GPU when DJL finds one, otherwise the CPU; on a Mac that is the CPU.
  On a Mac with 16 GB, `mps` runs out of memory with 2048 px tiles: there PyTorch builds the whole attention matrix of
  the first stage, 4 GB. With `tile=1024` it is 4–7× faster than the CPU, but see `tile`. In the extension's dialog,
  choosing the Apple GPU sets the tile to 1024 px, and a run with larger tiles on it asks first.
- `tile`: the tile side in px, by default the model's 2048, as `macrotome segment --tile`. Smaller tiles need less
  memory but change the result: on CMU-1, the quality layer at 1024 px has Dice 0.75 against 2048 px with SegFormer
  and 0.92 with SegFormer fast.
- `threshold`: default 0.5.
- `baseMpp`: the µm/px of level 0, for slides that don't record it.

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

The extension and the script do what `macrotome segment` does:

- They read the slide at 8 µm/px. They take the coarsest pyramid level that is at least as fine, then area-average it
  with OpenCV.
- They cut the image into 2048 px tiles that overlap by 512 px. Each side of a tile that is an edge of the image gets
  32 px of white, and the tile is padded with white to a multiple of 32. The tiles are blended with linear weights
  across the overlap.
- Pen takes precedence over tissue and quality.

Tile size, overlap, margin, resolution and layer names come from the model file. Model files exported before the
margin have none, and with them the results differ from the current package near the image's edges.

The comparisons in this section were made with the first release of SegFormer (`macrotome-segformer-0.1`) and have
not been repeated with `macrotome-segformer-0.2`.

Results on the public OpenSlide test slides, compared with `macrotome segment` on the CPU, SegFormer:

| Slide | Input image | Dice (tissue / pen / quality) |
|---|---|---|
| CMU-1-Small-Region | identical | 1 / 1 / 1 |
| CMU-1 written as OME-TIFF with tifffile (four tiles) | identical | 1 / 1 / 1 |
| CMU-1 | mean difference 0.16 grey levels | 0.9998 / 1 / 0.988 |

On CMU-1 the input images differ because QuPath decodes the JPEG tiles with OpenSlide and the package uses tifffile.
Given the same image, the labels are identical, with SegFormer fast too, and the extension's labels are identical to
the script's.

On an NVIDIA GPU with the bf16 files, compared with the package on the same GPU and the same image (the OME-TIFF),
31 tissue pixels differ with SegFormer and 35 with SegFormer fast, and quality Dice is 0.999. The package's own GPU and
CPU runs differ more: quality Dice 0.992.

On a Mac (M1 Pro, CPU), the extension's labels differ from those on Linux by at most 3 pixels per slide.

The comparisons below were made with the script before the margin, against the package of that time.

On a Mac, on the CPU or on the GPU with `tile=1024`, the labels differ from those on Linux by at most 9 pixels per
slide.

On 46 slides of macrotome's held-out set, also compared with the package on the CPU:
- 44 slides: the input image is identical. The labels are identical too, except for one pen pixel at the threshold
  on one slide.
- 2 slides: their pyramid levels are stored as SubIFDs of a plain TIFF, which neither Bio-Formats nor OpenSlide reads
  (Bio-Formats reads them in an OME-TIFF). QuPath therefore sees only level 0, and the script area-averages it, while
  the package reads the stored 8 µm/px level.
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
  The extension and the script warn when the image is coarser than 8 µm/px.
- NDPI pixels are not square (0.4564 × 0.4551 µm on CMU-1). The extension and the script, like the package, take the pixel width.

The annotations follow the pixel edges, so their area equals the pixel count of the layer. The package's GeoJSON
follows the pixel centres, so its polygons are 4 µm smaller on each side.

## License

The code is [Apache-2.0](LICENSE). The model weights are CC BY-NC-SA 4.0.
