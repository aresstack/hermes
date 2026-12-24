# Hermes

Hermes lets an assistant **see** the programs on your Windows desktop and **talk** with you by voice. It is a
standalone MCP service, started on its own like [Pyloros](https://github.com/aresstack/pyloros) and
[Argos](https://github.com/aresstack/argos), with its own connector. Nothing has to be built into the programs it
looks at.

| Tool | What it does |
| --- | --- |
| `windows` | Lists the open program windows: id, title, program, size. |
| `screenshot` | A picture of one window (also when other windows cover it) or of the whole desktop. |
| `speak` | Says a text through the loudspeakers with a local voice. |
| `listen` | Opens the microphone until you have spoken and paused, returns the text. |
| `ask` | `speak` followed by `listen` in one call. |
| `status` | Whether voice and speech recognition are ready, and how far model downloads are. |

Speech runs on the machine itself: nothing you say and nothing Hermes says is sent to a speech service.

- **Voice:** Piper voices on ONNX Runtime with the German phonemizer of
  [enterprise-ai-client](https://github.com/aresstack/enterprise-ai-client) (sources under
  `com.aresstack.enterpriseai.speech`, taken over unchanged). Default `de_DE-thorsten-high`.
- **Recognition:** Whisper `large-v3` on the NVIDIA graphics card, through the CUDA build of
  [whisper.cpp](https://github.com/ggml-org/whisper.cpp). Hermes starts whisper.cpp's server on a loopback port and
  keeps the model in graphics memory (about 3 GB). Measured on an RTX 5080 (24.12.2026): 0.56 s for a recording of
  6.8 s; the very first recognition after a start took 54 s, which Hermes spends on silence at startup.

  The program is the official Windows build of one pinned pre-release (`b5907`, `whisper-bin-win-cuda-12.4.0-x64.zip`,
  701 MB) and is unpacked only if its SHA-256 matches the one of that release. Updating means changing tag, file
  name and checksum in `GpuWhisper`.

  Until that is set up, and whenever it fails, the Whisper of
  [win-directml-java](https://github.com/aresstack/win-directml-java) takes over with the `small` model. Despite its
  name that library computes Whisper on the processor: a three-second sentence took about 5 s with `small` and about
  40 s with `large-v3-turbo` (Ryzen 9 3900X). `WHISPER_ENGINE=java` uses only this one.

Everything is fetched once on first start into `~/.hermes`: the voice (`rhasspy/piper-voices` on Hugging Face), the
whisper.cpp build (GitHub), its model (`ggerganov/whisper.cpp` on Hugging Face, 3 GB) and the fallback model
(`openai/whisper-small`). `status` shows the progress.

## Build

```
gradlew test bootJar
```

produces `build/libs/hermes.jar`. Java 21 exactly: the DirectML library uses Java 21 preview features.

## Try it locally

```
tools\run-local.ps1                         # loopback port 18099, no OAuth
tools\call.ps1                              # list the tools
tools\call.ps1 screenshot window=AiTrader   # writes build\call\screenshot.png
tools\call.ps1 speak "text=Hallo."
tools\call.ps1 listen
```

## Run under the AresStack webserver

Add a site with a managed application, as for Argos:

| Setting | Value |
| --- | --- |
| JAR | `services/hermes/application.jar` (the built `hermes.jar`) |
| Java | a Java 21 runtime |
| JVM arguments | `--enable-preview` `--enable-native-access=ALL-UNNAMED` `--add-modules=jdk.incubator.vector` |
| `SERVER_PORT` | a free loopback port, e.g. `8086` |
| `PUBLIC_ORIGIN` | `https://hermes.<your domain>` |
| `CENTRAL_OAUTH_ISSUER` | the same origin |
| `REQUIRED_SCOPE` | `hermes` |
| `SECURITY_MODE` | `central-oauth` |
| Health path | `/health` |

Optional: `VOICE` (Piper voice id), `WHISPER_ENGINE` (`gpu`, default, or `java`), `WHISPER_MODEL` (default
`large-v3` on the graphics card, `small` on the processor), `LANGUAGE` (default `de`), `MICROPHONE` (part of a microphone's name; default is the Windows default device, `status` lists the names),
`HERMES_HOME` (default `~/.hermes`).

Hermes must run in your own desktop session (the webserver you start yourself does that): a Windows service account
has no desktop to photograph, no microphone and no loudspeakers.

## Boundaries

- Hermes listens on loopback only; `SERVER_HOST` other than `127.0.0.1`/`::1` is refused. Access from outside goes
  through the webserver and its OAuth check.
- The microphone is open only during a `listen` or `ask` call, and a short tone marks the moment it opens.
- Hermes looks and talks. It does not click, type or change anything in the programs it shows.
