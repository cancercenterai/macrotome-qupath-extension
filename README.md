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

SCN files also hold a photo of the whole slide, which `QuPath script -i` opens first. Open the scan with
`-e "[--classname,OpenslideServerBuilder]"` or `-e "[--classname,BioFormatsServerBuilder,--series,1]"`.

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

## License

The code is [Apache-2.0](LICENSE). The model weights are CC BY-NC-SA 4.0.
