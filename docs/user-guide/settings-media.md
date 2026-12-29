# Settings: Audio, Image & Video

These groups of the [Settings](/settings) page decide how agents hear, speak, see, and make pictures and videos. Most features offer a cloud service, which costs money, and a local one, which runs on your machine.

| Feature | Default | Local choice needs |
|---|---|---|
| [Transcription](/guide#settings-media-transcription) | On, local | `uv` and `ffmpeg` |
| [Speech](/guide#settings-media-speech) | On, local | `uv`, or nothing extra |
| [OCR](/guide#settings-media-ocr) | On, once Tesseract is installed | Tesseract |
| [Image Captioning](/guide#settings-media-image-captioning) | Off | Ollama |
| [Image Generation](/guide#settings-media-image-generation) | Off | `uv` and a strong GPU |
| [Video Interpretation](/guide#settings-media-video-interpretation) | Automatic | `ffmpeg` |
| [Video Generation](/guide#settings-media-video-generation) | Off | `uv` and a strong GPU |

[`uv`](https://astral.sh/uv) is a free tool that JClaw uses to run Python programs. Local models download from the internet once. With a local choice, your files stay on this machine.

## Transcription

Transcription turns every audio attachment into text, so that a model that cannot hear can still read it.

| Choice | What leaves the machine | Cost |
|---|---|---|
| **Local** (default) | Nothing | Free |
| **OpenRouter** | The recording | OpenRouter bills you |

For **Local**, pick a model and press **Download**, or let the first recording download it.

| Model | Download | Good for |
|---|---|---|
| **Small** (default) | About 1 GB | Everyday voice notes |
| **Medium**, **Large v3 Turbo** | About 1.6 GB | Better accuracy |
| **Large v3** | About 3 GB | Best accuracy |
| **MERaLiON-3 3B** | About 6.6 GB | Southeast Asian speech |

:::note Your chat model may still get the recording
If an agent's model can hear audio, JClaw also sends it the recording itself, whatever you choose here.
:::

### Who said what {#diarization}

**Diarization** writes a transcript that names each speaker. It is off by default, and works even when transcription is off.

| Choice | What it does |
|---|---|
| **OpenRouter** | Sends the recording to a cloud model that hears audio. Tell the agent who is speaking to get real names. Costs money. |
| **llama.cpp**, **vLLM** | The same, on a server you run. Audio support there is experimental. |
| **Local** | Runs on this machine, and no audio leaves it. It calls people Speaker 1 and Speaker 2. |

**Local** needs `uv` and a free Hugging Face token. Enter the token under [Image Generation](/guide#settings-media-image-generation), with **Self-Hosted** selected.

On request, **Local** also labels each turn with the speaker's emotion. The default **Emotion model** covers English, Chinese, Malay, Tamil, and Indonesian. The others are for English only, and mislabel other languages.

## Speech

Speech reads replies aloud: with the speaker icon on a message, in voice mode, and in audio clips that agents make. Both engines run on this machine, are free, and send nothing out.

| Engine | Needs | Models |
|---|---|---|
| **Sidecar** (default) | `uv` | **Qwen3-TTS 0.6B** (default), a smaller 4-bit version, **Kokoro-82M**, and **Chatterbox**, the most natural but slowest |
| **JVM-native** | Nothing extra | **Piper Amy**, small, fast, and English only, and **Kokoro-82M (multilingual)** |

Some models let you pick a **Voice**. **Qwen3-TTS** and **Chatterbox** can also copy a voice. Press **Record** or **Upload** and give a few seconds of clear speech, under 10 MB.

**Keep warm** sets how many minutes the Sidecar model stays in memory after its last use. The default is 15, and 0 means always. A longer time makes the first reply faster but uses more memory, about 3 GB for Chatterbox.

## Voice Mode

These settings tune spoken conversations in [Chat](/guide#chat). Changes apply from your next voice session.

| Problem | Setting to change | Default |
|---|---|---|
| JClaw cuts you off when you pause | Raise **baseSilenceMs** | 500 |
| It cuts you off after a word such as "and" or "the" | Raise **maxSilenceMs** | 1500 |
| JClaw answers too slowly after you finish | Lower **baseSilenceMs** | 500 |
| Coughs or noise count as speech | Raise **speechStartMs** | 180 |
| You do not want live text while you speak | Switch off **partialsEnabled** | On |
| Speech starts late when a sentence is long | Lower **maxRunOnChars** | 220 |

Values ending in *Ms* are milliseconds. **baseSilenceMs** must not be higher than **maxSilenceMs**. The longer wait after "and" or "the" needs **partialsEnabled** on, and does not work with models that hear audio.

Voice mode always turns your speech into text on this machine, with the **Local** model from Transcription. The exception is an agent whose model hears audio: its provider gets your recording.

## OCR

OCR reads the text in pictures and scanned PDFs. It uses Tesseract, a free program on this machine, so nothing leaves it.

Install Tesseract, then restart JClaw. The page can show **active** before the restart, but OCR starts to work only after it.

| System | Command |
|---|---|
| macOS | `brew install tesseract` |
| Debian or Ubuntu | `apt-get install tesseract-ocr` |
| Windows | `winget install -e --id UB-Mannheim.TesseractOCR` |

The page shows **active** when it works, **disabled** when you switched it off, and **not detected** when JClaw cannot find it.

On Windows, the installer does not add Tesseract to your PATH. Set `ocr.tesseract.path` in `conf/application.conf` to its folder, not to the `.exe`, and restart JClaw. If the folder is wrong, JClaw logs a warning and looks on the PATH instead.

### Tesseract tuning

| Setting | Default | What it does |
|---|---|---|
| **languages** | `eng` | The languages to read, joined by `+`, such as `eng+fra`. Install each extra language first. |
| **timeout** | 60 | Seconds to spend on one picture. |
| **pdfStrategy** | `auto` | `auto` uses OCR only on PDFs without text. `ocr_only` ignores the PDF's own text. `no_ocr` never uses OCR. |

## Image Captioning

Captioning describes a picture in words for a chat model that cannot see. Models with vision get the picture itself. It is off by default, and such a model then gets only a "description unavailable" note.

| Choice | What leaves the machine | Cost |
|---|---|---|
| **Local VLM (Ollama)** | Nothing, if Ollama runs here | Free |
| **OpenRouter** | The picture | OpenRouter bills you |

To use Ollama:

1. Pull a model that can see, for example with `ollama pull moondream`.
2. Add it in [LLM Providers](/guide#settings-providers-llm-providers) and mark it as supporting vision.
3. Select it here as the **Vision model**.

## Image Generation

This lets agents draw pictures with the `generate_image` tool. It is off by default. Switch on **Enable image generation** and pick a backend. Then give the tool to an agent on its [Agents](/agents) page.

| Choice | Needs | What leaves the machine |
|---|---|---|
| **Black Forest Labs (Flux)** | An API key, entered here. It bills you. | The prompt, and any picture to change |
| **Replicate** | An API key, entered here. It bills you. | The same |
| **Self-Hosted (Flux 2 Klein)** | `uv`, a strong GPU, and a 13 GB download. Free. | Nothing |

For **Self-Hosted**, press **detect GPU** first. JClaw tells you whether this machine can run it. Then press **Download**.

The **Hugging Face token** is optional here, but [Who said what](/guide#settings-media-diarization) needs it for its **Local** choice.

## Video Interpretation

JClaw picks the first way that works for the agent's model:

1. The model can watch video, so it gets the clip.
2. You switched on **Dedicated video model**. That model watches the clip and describes it in words.
3. The model can see pictures, so it gets still frames from the clip.
4. [Image Captioning](/guide#settings-media-image-captioning) is on, so the model gets a description of the frames.

If none applies, the model gets only a note. The page shows which way your Main Agent uses.

With the first and third ways, the provider of the agent's model gets the clip or its frames.

A dedicated model can run on **OpenRouter**, **vLLM (self-hosted)**, **Ollama (local)**, or **Ollama (cloud)**. OpenRouter gets the whole clip, and the others get frames. The two cloud choices cost money.

| Setting | Default | What it does |
|---|---|---|
| **Seconds per frame** | 10 | JClaw takes one frame for this many seconds of video, from 1 to 60. A lower number shows more detail and costs more. |
| **Max frames per video** | 8 | The most frames from one video, from 2 to 32. |

## Video Generation

This lets agents make short videos with the `generate_video` tool. It is off by default. Switch it on, pick a backend, and give the tool to an agent on its [Agents](/agents) page. A clip takes minutes, and appears in the chat when it is ready.

| Choice | Needs | What to know |
|---|---|---|
| **Black Forest Labs (Flux)** | The key from [Image Generation](/guide#settings-media-image-generation) | Clips of 5 to 20 seconds with sound. |
| **Replicate (WAN 2, LTX, …)** | The key from Image Generation | A choice of many models. |
| **Self-Hosted (on this machine)** | `uv` and a strong GPU | Free, and nothing leaves the machine. |

The two cloud services get the agent's prompt and bill you.

:::gotcha Longer clips cost more
Black Forest Labs charges for each second of video. A clip is 5 seconds unless the agent asks for more.
:::

For **Self-Hosted**, press **detect GPU**. Each engine shows **ready**, **runs slow**, or why it cannot run here.

**Job timeout (minutes)** stops a video that takes too long. The default is 30.
