# Hermes

Hermes lets an assistant **see** the programs on your Windows desktop and **talk** with you by voice. It is a
standalone MCP service, started on its own like [Pyloros](https://github.com/aresstack/pyloros) and
[Argos](https://github.com/aresstack/argos), with its own connector. Nothing has to be built into the programs it
looks at.

| Tool | What it does |
| --- | --- |
| `windows` | Lists the open program windows: id, title, program, size. |
| `screenshot` | A picture of one window (also when other windows cover it) or of the whole desktop. |
| `speak` | Says a text through the loudspeakers with a local voice; `voice` names another Piper voice for this text. |
| `listen` | Opens the microphone until you have spoken and paused, returns the text. |
| `ask` | `speak` followed by `listen` in one call. |
| `status` | Whether voice and speech recognition are ready, and how far model downloads are. |

Speech runs on the machine itself: nothing you say and nothing Hermes says is sent to a speech service.

## For programs on the same computer

A program that runs as the same user can use ear and voice without MCP and OAuth, e.g. to let its user talk with
its own assistant as on the phone. At every start Hermes writes the address of this door and a fresh token into
its home folder: `local-endpoint.txt` (e.g. `http://127.0.0.1:8087/local`) and `local-token.txt`. The token goes
into `Authorization: Bearer ...`.

| Request | What it does |
| --- | --- |
| `POST /local/speak?voice=` | The body is the text, UTF-8. `voice` is optional: a Piper voice id such as `de_DE-ramona-low` for this utterance, so a program with several speakers gives each a voice of its own. Such a voice is fetched the first time it is asked for and keeps its own Piper program running; until it is on the machine, the usual voice speaks in its place and the answer says so. It may still be written while Hermes already speaks (a chunked upload): every sentence is spoken as soon as the space after its end has arrived. Answers when the last word has been spoken; closing the connection early drops what has not been said. |
| `POST /local/listen?wait=&max=&pause=&cue=&live=` | Opens the microphone until the user has spoken and paused. Answers `{"text": ..., "note": ...}`; `text` is empty when nobody spoke. With `live=true` the answer begins while the user still speaks and is one JSON object per line: `{"partial": ...}` with what has been understood so far (each replaces the one before and may correct it, about twice a second, only with the recognition on the graphics card), then the usual object as the last line, recognised anew from the whole recording; a failure after the first line is `{"error": ...}`. |
| `POST /local/listen/stop` | Ends the recording that is running at once, without waiting for the pause; the waiting `/local/listen` then answers with what was said so far. Answers whether a recording was running. |
| `GET /local/status` | Voice, recognition and microphone, as the `status` tool reports them. |

A request that came through a proxy (it carries `X-Forwarded-For`, `Forwarded`, `X-Forwarded-Host` or `Via`) is
refused with 403 whatever token it carries, so the door cannot be reached through the webserver in front of
Hermes. Checked in the running service: 200 with the token on the loopback address, 401 without it, 403 through
the public address.

- **Voice:** the Piper voice `de_DE-thorsten-high`, spoken by Piper's own program
  ([rhasspy/piper](https://github.com/rhasspy/piper), release `2023.11.14-2`, unpacked only if its checksum matches).
  It is understandable and fast enough for a live conversation: measured on the developer's machine
  (24.12.2026), 10.9 s of speech took 4.3 s to compute. Hermes keeps the program running and speaks sentence by
  sentence, computing the next one while one plays.

  Until Piper's program is there, and whenever it fails, the same voice is spoken through ONNX Runtime with the
  German phonemizer of [enterprise-ai-client](https://github.com/aresstack/enterprise-ai-client) (sources under
  `com.aresstack.enterpriseai.speech`, taken over unchanged). That phonemizer only approximates Piper's
  pronunciation; in a listening test single words were not understood.

  `VOICE_ENGINE=chatterbox` speaks with the lifelike Chatterbox Multilingual voice on the graphics card instead
  (set up with `tools/install-chatterbox.ps1`). It computes more slowly than it speaks (about 1.35 s per second of
  speech on an RTX 5080), so it is not suited to a live conversation.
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

Optional: `VOICE` (Piper voice id of the usual voice; callers may name others per utterance), `VOICE_ENGINE` (`piper`, default, or `chatterbox`), `VOICE_REFERENCE` (a
recording whose speaker Chatterbox imitates), `WHISPER_ENGINE` (`gpu`, default, or `java`), `WHISPER_MODEL` (default
`large-v3` on the graphics card, `small` on the processor), `LANGUAGE` (default `de`), `MICROPHONE` (part of a microphone's name; default is the Windows default device, `status` lists the names),
`HERMES_HOME` (default `~/.hermes`).

Hermes must run in your own desktop session (the webserver you start yourself does that): a Windows service account
has no desktop to photograph, no microphone and no loudspeakers.

## Boundaries

- Hermes listens on loopback only; `SERVER_HOST` other than `127.0.0.1`/`::1` is refused. Access from outside goes
  through the webserver and its OAuth check.
- The microphone is open only during a `listen` or `ask` call or a `/local/listen` request, and a short tone marks
  the moment it opens. A program that holds a conversation through the local door opens it once per turn of the
  user, not for the whole conversation.
- Hermes looks and talks. It does not click, type or change anything in the programs it shows.
