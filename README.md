# Hermes

Hermes lets an assistant **see** the programs on your Windows desktop and **talk** with you by voice. It is a
standalone MCP service, started on its own like [Pyloros](https://github.com/aresstack/pyloros) and
[Argos](https://github.com/aresstack/argos), with its own connector. Nothing has to be built into the programs it
looks at.

| Tool | What it does |
| --- | --- |
| `windows` | Lists the open program windows: id, title, program, size. |
| `screenshot` | A picture of one window (also when other windows cover it) or of the whole desktop. |
| `speak` | Says a text through the loudspeakers with a local voice; `voice` names another Piper voice or a speaker of a speech generator (`orpheus:Thomas`, `qwen:Serena`) for this text. |
| `listen` | Opens the microphone until you have spoken and paused, returns the text. |
| `ask` | `speak` followed by `listen` in one call. |
| `status` | Whether voice and speech recognition are ready, and how far model downloads are. |

Speech runs on the machine itself: nothing you say and nothing Hermes says is sent to a speech service.

## Two parts

| Module | What it is |
| --- | --- |
| `hermes-speech` | The library: ear and voice (Piper voices, the speech generators, Whisper, the open conversation). No HTTP, no MCP, no webserver. |
| `hermes-server` | The MCP service for an outside assistant, started by the AresStack webserver. It is one application of the library and adds the desktop tools and the door for other programs. |

`hermes-haru-test` is a small test program beside them for trying one voice of the library, see
[A voice that listens while it speaks](#a-voice-that-listens-while-it-speaks-haru-trial).

## Speech inside your own program

A Java program that wants to hear and speak takes `hermes-speech` and needs no service beside it:

```java
// ~/.hermes and Hermes's usual settings; fetches and starts nothing
try (Speech speech = Speech.open(Speech.Settings.usual(), "My program")) {
    speech.warmUp();                           // optional: load ahead what is already on the machine
    speech.voices().speak("de_DE-kerstin-low", "Guten Morgen.");
    Ear.Heard heard = speech.ear().listen(40, 12, 1500, true);
}
```

The voices are prepared with the first `voices()`, the recognition with the first `ear()`; what is missing on the
machine is fetched then, in the background. `close()` ends the programs that compute voices and recognition.
Every program that uses the library shares `~/.hermes`, so models and voices one of them fetched are there for
the others, and what two of them want at the same time is fetched once.

### One graphics card for all programs

Every program that uses the library also shares the graphics card: a model is loaded onto it **once**, however many
programs use it, whichever of them came first and however often one of them opens the library. No service has to run
for that.

- The first program that needs a model starts its process. The next ones find it, in a small folder that is the same
  for all of them (`~/.hermes/graphics-card`, whatever `HERMES_HOME` says), and send their requests to the same
  loopback port. The model computes them one after the other.
- The process belongs to none of them. It goes on when the program that started it ends, and it ends with the last
  one that uses it, also when that one crashed: under Windows it runs in a job object that only the programs using
  it hold.
- Before a model is loaded, its need is compared with what `nvidia-smi` says is free. A model that nobody is using
  (nobody is being listened to, no request is running, and the last one ended more than ten seconds ago) makes room
  for one that is needed, and comes back by itself when that one has gone. When there is still no room, loading is
  refused instead of overfilling the card, which would make everything on it slow: the recognition on the processor
  and the Piper voices take over, and `status` says what fills the card.

Recognition, Qwen3-TTS and Chatterbox work this way (`GraphicsCard`, `ModelServer`). Haru holds one conversation at
a time and serves only the program that began it, so a second program is told who has it; it gets its room the same
way, and when there is too little even then, the user is told before and decides. Orpheus lies in Ollama, which loads
it once for all programs by itself; the Piper voices and the recognition that stands by use the processor. A new
model that comes with an HTTP server of its own needs only the call that starts it.

The program must run on Java 21 with `--enable-preview --add-modules=jdk.incubator.vector
--enable-native-access=ALL-UNNAMED`, as the service does. `gradlew publishToMavenLocal` publishes
`com.aresstack:hermes-speech`.

## For programs on the same computer that are not Java

A Java program takes the library (above). Any other program that runs as the same user can use ear and voice
of the running service without MCP and OAuth, e.g. to let its user talk with
its own assistant as on the phone. At every start Hermes writes the address of this door and a fresh token into
its home folder: `local-endpoint.txt` (e.g. `http://127.0.0.1:8087/local`) and `local-token.txt`. The token goes
into `Authorization: Bearer ...`.

| Request | What it does |
| --- | --- |
| `POST /local/speak?voice=` | The body is the text, UTF-8. `voice` is optional: a Piper voice id such as `de_DE-ramona-low` or a generator's speaker such as `orpheus:Thomas` for this utterance (several separated by commas: the first that can speak right now does, e.g. `qwen:Serena,de_DE-kerstin-low`), so a program with several speakers gives each a voice of its own. Such a voice is fetched the first time it is asked for and keeps its own Piper program running; until it is on the machine, the usual voice speaks in its place and the answer says so. It may still be written while Hermes already speaks (a chunked upload): every sentence is spoken as soon as the space after its end has arrived. Answers when the last word has been spoken; closing the connection early drops what has not been said. |
| `POST /local/listen?wait=&max=&pause=&cue=&live=` | Opens the microphone until the user has spoken and paused. Answers `{"text": ..., "note": ...}`; `text` is empty when nobody spoke. With `live=true` the answer begins while the user still speaks and is one JSON object per line: `{"partial": ...}` with what has been understood so far (each replaces the one before and may correct it, about twice a second, only with the recognition on the graphics card), then the usual object as the last line, recognised anew from the whole recording; a failure after the first line is `{"error": ...}`. |
| `POST /local/listen/open?wait=&max=&pause=` | The user's next turn in a conversation in which the microphone stays open: no tone, and the call may run while Hermes speaks. The user can begin in the middle of Hermes's sentence; Hermes then falls silent at once. What counts as taking the word is words of the user's own: not noise, not a sound of listening along ("mhm", "ja", "okay"), not Hermes's own voice coming back from the loudspeakers. One word that asks to stop ("stopp", "warte", "moment") is enough, otherwise it takes two. One JSON object per line: `{"interrupting": sentence}` once, when the user takes the word while Hermes has it (the sentence the voice was cut off in; empty when it had not begun to speak), `{"partial": ...}` as with `live`, then `{"text": ..., "note": ...}`. `wait` counts only while Hermes is silent and has nothing to say. Interrupting a sentence needs the recognition on the graphics card, because the recording is read about twice a second; on the processor the user's turn begins only while Hermes is silent. |
| `POST /local/listen/stop` | Ends the recording that is running at once, without waiting for the pause; the waiting `/local/listen` then answers with what was said so far. Answers whether a recording was running. |
| `GET /local/status` | Voice, recognition and microphone, as the `status` tool reports them. |
| `GET /local/voices` | The speech generators beyond Piper as JSON: per generator its `voices` (the names to pass as `voice`), `download` and `graphicsMemory` (what adding it costs), `licence`, `state` (`missing`, `loading`, `installed`, `ready`) and `steps` with `done`/`total` bytes of a running download. |
| `POST /local/voices/install?generator=` | Fetches a generator's runtime and model because the user asked for it (`orpheus` or `qwen`). Answers at once; `GET /local/voices` shows the progress. |
| `POST /local/voices/cancel?generator=` | Stops that. What is complete stays, a later install continues. |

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

  **Experimental, may be removed again:** `VOICE_ENGINE=chatterbox` speaks with the lifelike Chatterbox
  Multilingual voice on the graphics card instead (set up with `tools/install-chatterbox.ps1`, needs Python). It
  computes more slowly than it speaks (about 1.35 s per second of speech on an RTX 5080), so it is not suited to a
  live conversation. No program offers it.
- **Recognition:** Whisper `large-v3` on the NVIDIA graphics card, through the CUDA build of
  [whisper.cpp](https://github.com/ggml-org/whisper.cpp). Hermes starts whisper.cpp's server on a loopback port and
  keeps the model in graphics memory (3.8 GB), once for all programs that listen. Measured on an RTX 5080
  (24.12.2026): 0.56 s for a recording of 6.8 s; the very first recognition after a start took 54 s, which Hermes
  spends on silence at startup.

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

produces `hermes-server/build/libs/hermes.jar`. Java 21 exactly: the DirectML library uses Java 21 preview features.

## Try it locally

```
tools\run-local.ps1                         # loopback port 18099, no OAuth
tools\call.ps1                              # list the tools
tools\call.ps1 screenshot window=AiTrader   # writes build\call\screenshot.png
tools\call.ps1 speak "text=Hallo."
tools\call.ps1 listen
```

## Update a running installation (Windows)

`tools\update.ps1` fetches the newest `main`, builds the JAR and copies it to where the webserver runs it:

```powershell
tools\update.ps1 -Target C:\AresStack\services\hermes   # first time; the folder is remembered
tools\update.ps1                                         # every time after that
```

`-Target` is the folder (`application.jar` is written into it) or the JAR file itself; it is remembered in
`%USERPROFILE%\.hermes\update-target.txt`, and `HERMES_TARGET` works too. `-Branch <name>` fetches another branch,
`-NoFetch` builds the folder as it is. Stop Hermes in the webserver first when the copy is refused (a running
Hermes holds its JAR), and start it again afterwards.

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

Optional: `VOICE` (Piper voice id of the usual voice; callers may name others per utterance), `VOICE_ENGINE` (`piper`, default, or the experimental `chatterbox`), `VOICE_REFERENCE` (a
recording whose speaker Chatterbox imitates), `WHISPER_ENGINE` (`gpu`, default, or `java`), `WHISPER_MODEL` (default
`large-v3` on the graphics card, `small` on the processor), `LANGUAGE` (default `de`), `MICROPHONE` (part of a microphone's name; default is the Windows default device, `status` lists the names),
`HERMES_HOME` (default `~/.hermes`). Speech generators: `OLLAMA_URL` (default `http://127.0.0.1:11434`, must be on this computer), `ORPHEUS_MODEL` (Orpheus' name in Ollama, default `hf.co/freddyaboulton/3b-de-ft-research_release-Q4_K_M-GGUF`; `hf.co/lex-au/Orpheus-3b-German-FT-Q8_0.gguf` is the larger one), `QWEN_MODEL` (default `Qwen/Qwen3-TTS-12Hz-1.7B-CustomVoice`; `Qwen/Qwen3-TTS-12Hz-0.6B-CustomVoice` is the smaller one).

Hermes must run in your own desktop session (the webserver you start yourself does that): a Windows service account
has no desktop to photograph, no microphone and no loudspeakers.

## Boundaries

- Hermes listens on loopback only; `SERVER_HOST` other than `127.0.0.1`/`::1` is refused. Access from outside goes
  through the webserver and its OAuth check.
- The microphone is open only during a `listen` or `ask` call or a `/local/listen` request, and a short tone marks
  the moment it opens. A program that holds a conversation through the local door opens it once per turn of the
  user, or, with `/local/listen/open`, keeps it open without a tone for as long as the conversation runs, so the
  user can speak into Hermes's sentence. Nothing recorded is kept: while waiting, only the last seconds are held
  in memory.
- Hermes looks and talks. It does not click, type or change anything in the programs it shows.

## Speech generators: Orpheus and Qwen3-TTS

Piper is the voice for every day: small, on the processor, there at once. Two larger models on the graphics card
sound more alive. They are **not fetched by Hermes on its own**: a program offers them to its user
(`GET /local/voices`) and Hermes fetches one when the user asks (`POST /local/voices/install`). A caller names a
speaker as `<generator>:<speaker>`. Until a generator is on the machine and loaded, and whenever it fails, a Piper
voice speaks: the one named after it (`qwen:Serena,de_DE-kerstin-low`), otherwise the usual one; the answer says so.

| Generator | Speakers | Runs on | Fetched | Graphics memory (estimate) |
|---|---|---|---|---|
| `orpheus`: Orpheus 3B, German version (Canopy Labs, Apache 2.0) | Thomas, Max, Jana | Ollama on this computer writes the sound codes; Hermes turns them into sound with the SNAC decoder (MIT) on ONNX Runtime, no Python | model through Ollama (about 2.4 GB as Q4, 4 GB as Q8), decoder from Hugging Face (about 50 MB) | 3.5 GB (Q4), 5 GB (Q8) |
| `qwen`: Qwen3-TTS CustomVoice (Alibaba Qwen, Apache 2.0) | Serena, Vivian, Sohee, Ono_Anna, Ryan, Aiden, Uncle_Fu, Dylan, Eric | the server of [speech.cpp](https://github.com/nyosegawa/speech.cpp) 0.21.0 (MIT, Vulkan), no Python | program from GitHub (22 MB) and 8-bit model from Hugging Face (2.3 GB, 1.2 GB for 0.6B) into `~/.hermes/qwen`, each in one fixed version and checked against its SHA-256 | 2.5 GB (1.7B), 1.5 GB (0.6B) |

Orpheus needs a running [Ollama](https://ollama.com); Hermes does not install it. Ollama unloads the model by itself
when it has not been used for 15 minutes. Qwen stays loaded as long as a program that speaks with it runs, unless
another model needs the room. The Qwen speakers are native speakers of Chinese, English, Japanese and Korean who
also speak German; the German Orpheus speakers are German.

**State: untested on a real machine.** The parts that need no model are covered by tests (who speaks when, the
token layout of Orpheus, the calls to Ollama and Hugging Face, the door). That Ollama hands out Orpheus' sound
tokens as text, that the SNAC decoder file loads in ONNX Runtime 1.17, how Qwen sounds in German on speech.cpp
and what the two cost in graphics memory and time to the first sound beside Whisper is still to be measured. Until
then the former way of Qwen, a Python server with PyTorch, is still in the library; the JVM argument
`-Dhermes.qwen.engine=python` takes it, and nothing offers it.

## A voice that listens while it speaks: Haru (trial)

Piper and the generators speak a text they are given. Haru-4B (higurashi-ai, Apache 2.0) is another kind of model:
it hears the microphone and speaks at the same time, one frame of 133 ms at 24 kHz after the other, in nine
languages. It holds a conversation by itself. It is a base model: no source of facts, and it cannot speak a given
text word for word.

The library's seam for such a model is `ConversationVoice`: begin a conversation with a character card, a language
and, if wanted, a recording whose voice it takes over; give it the microphone's sound frame by frame and get its
own sound and text back; mute it without ending the conversation; end it, which frees the graphics memory.
`HaruVoice` is the first implementation. It computes on the graphics card through
[speech.cpp](https://github.com/nyosegawa/speech.cpp) (MIT), whose worker process it starts for one conversation
and ends with it (`SpeechCpp`, `ModelFile` and `SpeechCppWorker` take any model speech.cpp computes). There is no
way back to the processor or to another voice: what fails is reported in clear words.

Nothing is fetched unless the user asks (`install()`), and then exactly this, each used only after its SHA-256
matched:

| What | Source | Size | SHA-256 |
|---|---|---|---|
| speech.cpp 0.21.0, Vulkan build for Windows | GitHub `nyosegawa/speech.cpp`, release `v0.21.0`, `speech-0.21.0-windows-x64-vulkan.zip` | 22 MB | `1859732d6be42b0856af00b8bf1d7b8609a25822f8f7bfb357dd0a5e830e1945` |
| `Haru-4B-Q8_0.gguf` | Hugging Face `sakasegawa/Haru-4B-GGUF`, revision `fc026182f7bbfaa0400b2d44358a5e9e327b957f` | 6.6 GB | `c372a527e63ca4251429a48863535b8bca03ebd6f414bbf31f28a9d175349934` |

Both are public. Hermes sends no access key, and a file that wanted a sign-in is reported, not got around. A
download that was interrupted goes on where it ended. Runtime and model lie in `~/.hermes/haru` or in the folder
the user chose (`HaruVoice.place`, remembered in `~/.hermes/haru-ort.txt`), so seven gigabytes need not be on the
system drive. A model file that speech.cpp itself fetched earlier is checked and used instead of fetched again.

`hermes-haru-test` is the test program to try it with, a Gradle subproject of its own. A double click on

```
tools\haru.cmd
```

opens its window (it builds the program first when the sources changed, and finds Java 21 by itself): fetching
with size, progress and cancel; the folder; language; the character card, of which two come with it, one for a
free conversation and one that only asks back and states nothing; the longest duration (900 s, and a graphics
card that is too full for it, also without the models that nobody is using, is reported, the limit is never lowered
silently); microphone and output device; a
reference recording. The microphone is open from the beginning of a conversation to its end. A conversation
leaves a folder under `gespraeche` with both sides as WAV files, the computing time of every frame, and a report:
median and 99th percentile of the computing time per frame, frames left out because the voice fell behind, gaps
in the output, the most graphics memory in use, the time to Haru's first sound, Haru's text with its times, and
every sentence of it that holds a number, a price, a company name or a judgement about securities. The first run
wants headphones.

For a machine nobody sits at, the program (`gradlew :hermes-haru-test:installDist`, then
`hermes-haru-test\build\install\hermes-haru-test\bin\hermes-haru-test`) takes a word: `laden [folder]` fetches
and checks, `messen recording.wav [rueckfragen]` holds a conversation with a recording in the microphone's place
and plays nothing, `ton` gives the running output silence, `fenster` builds the window without showing it.

**State (02.01.2027).** Measured on an RTX 5080, with recordings in the microphone's place and while two Whisper
servers held 7.6 GB of the card's 16 GB: the model was loaded after 10 to 13 s (66 s the first time), a frame
took 71 to 73 ms in the middle and 74 to 77 ms at the 99th percentile, the card stood at 15.1 GB. The running
output took 300 frames of silence without a gap. Not run yet: a real microphone, audible output, the echo
cancellation together with Haru, a reference recording. Everything else is covered by tests that need no
microphone, loudspeaker, graphics card or network.
