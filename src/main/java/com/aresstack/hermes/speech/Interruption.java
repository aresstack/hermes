package com.aresstack.hermes.speech;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Decides from the words understood while Hermes itself is speaking whether the user is saying something that
 * should stop it. Sound alone decides nothing: a door, a cough or a keyboard are loud too, and over loudspeakers
 * the microphone hears Hermes's own voice all the time. So it takes words, and words that are not Hermes's own.
 *
 * <ul>
 *   <li>Words the voice is saying itself (heard back through the loudspeakers) do not count, also when they
 *       were understood a little differently.</li>
 *   <li>Sounds of listening along ("mhm", "ja", "okay", "genau") do not count: who says them wants the voice to
 *       go on.</li>
 *   <li>Sentences Whisper is known to invent for noise do not count.</li>
 *   <li>A word that asks to stop ("stopp", "warte", "moment") is enough by itself; otherwise it takes two
 *       words.</li>
 * </ul>
 */
final class Interruption {
    /** @param words the words that count as the user's, as understood */
    record Verdict(boolean interrupts, List<String> words) {
    }

    /** Listening along: the speaker should go on. */
    private static final Set<String> ALONG = Set.of("äh", "ähm", "öh", "öhm", "eh", "hm", "hmm", "mhm", "mh", "mmh",
            "mm", "aha", "ah", "ach", "oh", "ja", "jaja", "jo", "ok", "okay", "oke", "genau", "klar", "gut", "richtig",
            "stimmt", "so", "na", "tja", "soso", "achso", "verstehe", "interessant", "schön", "super", "und", "also");
    /** Asking for the word: one of these is enough. */
    private static final Set<String> STOP = Set.of("stopp", "stop", "halt", "warte", "wart", "moment", "sekunde",
            "entschuldigung", "nein", "nee", "falsch", "quatsch", "ruhe", "pause", "hallo", "frage");
    /** What Whisper writes for sound without speech; German models were trained on a lot of subtitles. */
    private static final Pattern INVENTED = Pattern.compile("(?i)untertitel(ung)?\\b.*|copyright\\b.*|vielen dank fürs zu(schauen|hören)|danke fürs zu(schauen|hören)"
            + "|bis zum nächsten mal|das war's für heute|tschüss?[.!]?$|\\[[^\\]]*\\]|\\([^)]*\\)|\\*[^*]*\\*");
    private static final Pattern NOT_A_WORD = Pattern.compile("[^\\p{L}\\p{Nd}]+");

    private Interruption() {
    }

    /**
     * @param heard what was understood from the microphone in the last seconds
     * @param own   what Hermes was saying during those seconds; empty when its voice cannot reach the microphone
     */
    static Verdict of(String heard, String own) {
        List<String> ownWords = words(own);
        Set<String> known = new HashSet<>(ownWords);
        List<String> counted = new ArrayList<>();
        boolean stop = false;
        for (String word : words(heard)) {
            if (word.chars().anyMatch(Character::isDigit)) continue; // a number is written in too many ways
            if (known.contains(word) || resembles(word, ownWords)) continue;
            if (STOP.contains(word)) {
                stop = true;
                counted.add(word);
            } else if (!ALONG.contains(word) && word.length() > 1) {
                counted.add(word);
            }
        }
        return new Verdict(stop || counted.size() >= 2, counted);
    }

    /**
     * What the user said without the words of Hermes's own voice that were recorded before them: a recording
     * that begins while the voice was still speaking starts with its last words.
     */
    static String withoutOwn(String heard, String own) {
        if (heard == null || heard.isBlank()) return "";
        String text = INVENTED.matcher(heard).replaceAll(" ").replaceAll("\\s+", " ").strip();
        List<String> ownWords = words(own);
        if (ownWords.isEmpty()) return text;
        String[] spoken = text.split(" ");
        // The longest beginning that is a passage of the voice's own text, word for word (or nearly).
        int best = 0;
        for (int from = 0; from < ownWords.size(); from++) {
            int run = 0, at = from;
            while (run < spoken.length && at < ownWords.size() && same(word(spoken[run]), ownWords.get(at))) {
                run++;
                at++;
            }
            best = Math.max(best, run);
        }
        if (best < 3) return text;
        StringBuilder rest = new StringBuilder();
        for (int i = best; i < spoken.length; i++) rest.append(spoken[i]).append(' ');
        return rest.toString().strip();
    }

    static List<String> words(String text) {
        List<String> words = new ArrayList<>();
        if (text == null) return words;
        String clean = INVENTED.matcher(text).replaceAll(" ");
        for (String piece : NOT_A_WORD.split(clean.toLowerCase(Locale.GERMAN))) {
            if (!piece.isEmpty()) words.add(piece);
        }
        return words;
    }

    private static String word(String written) {
        return NOT_A_WORD.matcher(written.toLowerCase(Locale.GERMAN)).replaceAll("");
    }

    private static boolean resembles(String word, List<String> own) {
        for (String other : own) if (same(word, other)) return true;
        return false;
    }

    /**
     * The same word as it may come back through loudspeaker, room and recognition: a letter off, an ending
     * missing because the recording began or ended inside the word, or a compound heard as its parts.
     */
    static boolean same(String heard, String said) {
        if (heard.equals(said)) return true;
        int shorter = Math.min(heard.length(), said.length());
        if (shorter < 4) return false;
        if (said.startsWith(heard) || said.endsWith(heard) || heard.startsWith(said) || heard.endsWith(said)) return true;
        return distance(heard, said) <= (shorter >= 8 ? 2 : 1);
    }

    private static int distance(String a, String b) {
        if (Math.abs(a.length() - b.length()) > 2) return 3;
        int[] before = new int[b.length() + 1], row = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) before[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            row[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                row[j] = Math.min(Math.min(row[j - 1], before[j]) + 1,
                        before[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            }
            int[] swap = before;
            before = row;
            row = swap;
        }
        return before[b.length()];
    }
}
