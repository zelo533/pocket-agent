# Pocket Agent

A coding and device agent for Android, in the style of terminal coding agents: it reads and edits files,
runs commands, shows you every change, and asks before it acts. The model can run **on the phone itself**,
on a machine you host, or behind an API.

> **Status: early development.** There is no release yet. The agent core and the on-device engine exist;
> the app around them is being built.

## Where the model runs

| | What you need |
|---|---|
| On the phone | Snapdragon 8 Gen 2 class or newer, 12 GB RAM, about 14 GB of free storage |
| Your own machine | Any OpenAI-compatible server: llama.cpp, Ollama, vLLM and others |
| An API | An Anthropic or OpenAI-compatible key |

On the phone it runs [Qwen4-35B-A3B](https://huggingface.co/Qwen/Qwen4-35B-A3B), with all its experts, through
[Tarkh](https://github.com/RubenTorney/tarkh). The model is larger than the memory Android leaves free, so parts
of it are read from storage while it answers.

## The uncensored option

[OpenUncensored](https://huggingface.co/OpenUncensored/Qwen4-35B-A3B-Uncensored) removed Qwen4's refusals by
changing every layer output on layers 8 to 33 as `W' = W - 1.5 · B Bᵀ W`, with one pair of directions `B` per layer.
A layer's output is linear in those weights, so the same change can be applied to the output while the model runs.
This project does that: a 426 KB file instead of new weights. `tools/extract_direction.py` recovers the file from the
two public checkpoints and checks that the routed experts follow the same rule.

You are responsible for what you do with it. An uncensored model also follows bad instructions more readily, so
text it reads from web pages or messages is a real risk. The default mode asks before every change.

## Layout

| Path | Content |
|---|---|
| `core/` | Agent loop, model providers, tools, permissions, plugins. Plain Kotlin, no Android |
| `engine/` | Build script and patches for the on-device engine |
| `tools/` | Direction extractor and phone benchmark |

## Build

```sh
gradle :core:test                          # JDK 21, Gradle 9
ANDROID_NDK_HOME=/path/to/ndk engine/build.sh
```

## Licence

AGPL-3.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Not affiliated with Anthropic or Alibaba Cloud.
