import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Compares the played probe with the microphone recording WITHOUT moving any audio off this machine: prints
 * per segment (sweep, five sentences) when its echo arrives in the recording, how strongly it correlates and
 * how loud it is. Only these numbers leave the machine, the sound stays on Z:.
 *
 *   java EchoAnalyze <probe.wav> <mic.wav>
 */
public final class EchoAnalyze {
    public static void main(String[] args) throws Exception {
        float[] probe = read(new File(args[0]));   // resampled to 16 kHz
        float[] mic = read(new File(args[1]));
        // Segments of the probe: sound with pauses of at least 0.3 s between them.
        List<int[]> segments = segments(probe);
        System.out.println("Segmente der Probe: " + segments.size());
        double floor = rms(mic, 0, Math.min(mic.length, 8000));
        System.out.println(String.format(Locale.ROOT, "Grundpegel Mikrofon (erste 0,5 s): %.5f", floor));
        // Coarse correlation at 2 kHz, search window 0..12 s behind the segment's own place.
        for (int i = 0; i < segments.size(); i++) {
            int[] seg = segments.get(i);
            float[] template = dec(probe, seg[0], Math.min(seg[1], seg[0] + 3 * 16000));
            int from = Math.max(0, seg[0] - 16000), to = Math.min(mic.length, seg[1] + 12 * 16000);
            float[] window = dec(mic, from, to);
            double best = -1, bestOff = 0, second = -1;
            for (int off = 0; off + template.length <= window.length; off++) {
                double dot = 0, energy = 1e-9;
                for (int j = 0; j < template.length; j++) {
                    dot += template[j] * window[off + j];
                    energy += window[off + j] * window[off + j];
                }
                double score = dot / Math.sqrt(energy);
                if (score > best) { second = best; best = score; bestOff = off; }
            }
            double tNorm = 0;
            for (float v : template) tNorm += v * v;
            double corr = best / Math.sqrt(tNorm + 1e-9);
            int atMic = from + (int) (bestOff * 8);
            double delayMs = (atMic - seg[0]) / 16.0;
            double level = rms(mic, atMic, Math.min(mic.length, atMic + (seg[1] - seg[0])));
            System.out.println(String.format(Locale.ROOT,
                    "Segment %d: Probe bei %.2f s, Echo bei %.2f s (Verzug %.0f ms), Korrelation %.3f, Pegel %.5f",
                    i, seg[0] / 16000.0, atMic / 16000.0, delayMs, corr, level));
        }
        // Level profile in quarter seconds, to see exactly where sound was.
        StringBuilder profile = new StringBuilder("Pegel je 1/4 s: ");
        for (int s = 0; s * 4000 < mic.length; s++) {
            profile.append(String.format(Locale.ROOT, "%.3f ", rms(mic, s * 4000, Math.min(mic.length, (s + 1) * 4000))));
        }
        System.out.println(profile.toString().strip());
    }

    private static List<int[]> segments(float[] probe) {
        List<int[]> segments = new ArrayList<>();
        int start = -1, quiet = 0;
        for (int i = 0; i < probe.length; i += 160) {
            boolean loud = rms(probe, i, Math.min(probe.length, i + 160)) > 0.02;
            if (loud) {
                if (start < 0) start = i;
                quiet = 0;
            } else if (start >= 0 && (quiet += 160) > 4800) {
                segments.add(new int[]{start, i - quiet});
                start = -1;
            }
        }
        if (start >= 0) segments.add(new int[]{start, probe.length});
        return segments;
    }

    private static double rms(float[] x, int from, int to) {
        double energy = 0;
        for (int i = from; i < to; i++) energy += x[i] * x[i];
        return Math.sqrt(energy / Math.max(1, to - from));
    }

    /** Every 8th sample of 16 kHz: 2 kHz, enough to place an echo. */
    private static float[] dec(float[] x, int from, int to) {
        float[] out = new float[Math.max(0, (to - from) / 8)];
        for (int i = 0; i < out.length; i++) out[i] = x[from + i * 8];
        return out;
    }

    private static float[] read(File file) throws Exception {
        try (AudioInputStream audio = AudioSystem.getAudioInputStream(file)) {
            float rate = audio.getFormat().getSampleRate();
            byte[] data = audio.readAllBytes();
            int n = data.length / 2;
            float[] samples = new float[n];
            for (int i = 0; i < n; i++) {
                samples[i] = (short) ((data[2 * i] & 0xff) | (data[2 * i + 1] << 8)) / 32768f;
            }
            if (Math.abs(rate - 16000f) < 1) return samples;
            float[] out = new float[(int) (n * 16000.0 / rate)];
            for (int i = 0; i < out.length; i++) {
                double at = i * rate / 16000.0;
                int a = (int) at;
                double frac = at - a;
                out[i] = (float) ((1 - frac) * samples[Math.min(n - 1, a)] + frac * samples[Math.min(n - 1, a + 1)]);
            }
            return out;
        }
    }
}
