import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.TargetDataLine;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * Plays a WAV over the loudspeakers (through Windows' own player, which is audible on the Sound Blaster AE-7)
 * and records the microphone meanwhile: raw material for measuring the room's echo. Writes the recording as
 * 16-bit mono WAV and prints a level profile, so a remote caller can see whether anything was heard at all.
 *
 *   java EchoProbe <play.wav> <out.wav>
 */
public final class EchoProbe {
    public static void main(String[] args) throws Exception {
        File play = new File(args[0]), out = new File(args[1]);
        long frames;
        float playRate;
        try (AudioInputStream audio = AudioSystem.getAudioInputStream(play)) {
            frames = audio.getFrameLength();
            playRate = audio.getFormat().getSampleRate();
        }
        int recordSeconds = (int) (frames / playRate) + 4;
        TargetDataLine line = null;
        AudioFormat format = null;
        for (float rate : new float[]{16000f, 48000f, 44100f}) {
            AudioFormat wanted = new AudioFormat(rate, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, wanted);
            if (AudioSystem.isLineSupported(info)) {
                line = (TargetDataLine) AudioSystem.getLine(info);
                format = wanted;
                break;
            }
        }
        if (line == null) {
            System.out.println("KEIN MIKROFON: keine Aufnahme moeglich.");
            return;
        }
        System.out.println("Aufnahme: " + recordSeconds + " s mit " + (int) format.getSampleRate() + " Hz");
        line.open(format);
        line.start();
        final String path = play.getAbsolutePath().replace("'", "''");
        final String device = args.length > 2 ? args[2] : "";
        Thread playback = new Thread(() -> {
            try {
                Thread.sleep(1500);
                ProcessBuilder player = device.isEmpty()
                        ? new ProcessBuilder("powershell", "-NoProfile", "-Command",
                                "(New-Object Media.SoundPlayer '" + path + "').PlaySync()")
                        : new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                                new File(play.getParentFile(), "play-on-device.ps1").getAbsolutePath(),
                                play.getAbsolutePath(), device);
                Process running = player.redirectErrorStream(true).start();
                new java.io.BufferedReader(new java.io.InputStreamReader(running.getInputStream())).lines()
                        .forEach(said -> System.out.println("[player] " + said));
                running.waitFor();
                System.out.println("Wiedergabe beendet.");
            } catch (Exception failed) {
                System.out.println("Wiedergabe fehlgeschlagen: " + failed);
            }
        });
        playback.setDaemon(true);
        playback.start();
        ByteArrayOutputStream recording = new ByteArrayOutputStream();
        byte[] buffer = new byte[(int) format.getSampleRate() / 5 * 2];
        long end = System.currentTimeMillis() + recordSeconds * 1000L;
        while (System.currentTimeMillis() < end) {
            int read = line.read(buffer, 0, buffer.length);
            if (read > 0) recording.write(buffer, 0, read);
        }
        line.stop();
        line.close();
        byte[] data = recording.toByteArray();
        ByteBuffer wav = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        int rate = (int) format.getSampleRate();
        wav.put("RIFF".getBytes()).putInt(36 + data.length).put("WAVEfmt ".getBytes()).putInt(16);
        wav.putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2);
        wav.putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(data.length);
        try (FileOutputStream file = new FileOutputStream(out)) {
            file.write(wav.array());
            file.write(data);
        }
        StringBuilder profile = new StringBuilder();
        int perSecond = rate;
        for (int s = 0; s * perSecond * 2 < data.length; s++) {
            double energy = 0;
            int from = s * perSecond * 2, to = Math.min(data.length, from + perSecond * 2);
            for (int i = from; i + 1 < to; i += 2) {
                double value = (short) ((data[i] & 0xff) | (data[i + 1] << 8)) / 32768.0;
                energy += value * value;
            }
            profile.append(String.format(Locale.ROOT, "%.4f ", Math.sqrt(energy / ((to - from) / 2.0))));
        }
        System.out.println("Geschrieben: " + out.getAbsolutePath() + " (" + data.length / 2 / rate + " s)");
        System.out.println("Pegel je Sekunde: " + profile.toString().strip());
    }
}
