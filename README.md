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
- **Recognition:** Whisper on DirectML through
  [win-directml-java](https://github.com/aresstack/win-directml-java), as in Space Harvester. Default `small`.

  | Model (`WHISPER_MODEL`) | Download | Answer after a 3 s sentence¹ |
  | --- | --- | --- |
  | `tiny` | 150 MB | 5–9 s, many wrong words |
  | `small` (default) | 925 MB | 5–7 s |
  | `large-v3-turbo` | 1.5 GB | about 40 s |

  ¹ Measured once on one machine (Ryzen 9 3900X, 24.12.2026), including the 1 s pause that ends the answer. The
  sentence came from the Piper voice over the sound card's loopback input, so the wording errors seen there say
  little about a human speaker; the times do carry over.

Both models are fetched once from Hugging Face on first start (`rhasspy/piper-voices`, `openai/whisper-<id>`) into
`~/.hermes`. Until the Whisper model is there, Hermes uses a model Space Harvester already installed
(`~/.space-harvester/models`), if there is one. `status` shows the progress.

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

Optional: `VOICE` (Piper voice id), `WHISPER_MODEL` (`tiny` … `large-v3-turbo`, `large-v3`), `LANGUAGE` (default
`de`), `MICROPHONE` (part of a microphone's name; default is the Windows default device, `status` lists the names),
`HERMES_HOME` (default `~/.hermes`).

Hermes must run in your own desktop session (the webserver you start yourself does that): a Windows service account
has no desktop to photograph, no microphone and no loudspeakers.

## Boundaries

- Hermes listens on loopback only; `SERVER_HOST` other than `127.0.0.1`/`::1` is refused. Access from outside goes
  through the webserver and its OAuth check.
- The microphone is open only during a `listen` or `ask` call, and a short tone marks the moment it opens.
- Hermes looks and talks. It does not click, type or change anything in the programs it shows.
