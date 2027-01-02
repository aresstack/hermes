package com.aresstack.hermes.haru;

import com.aresstack.hermes.speech.LiveConversation.Said;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Finds in what Haru said the sentences a person has to look at: those with numbers, prices, company names or
 * judgements about securities. Haru is no source of facts, so every such sentence is laid before the user; the
 * search errs on the side of showing a sentence too many.
 */
final class Claims {
    /** One sentence of the voice with the moment it began and what was found in it; nothing found: no kinds. */
    record Sentence(double seconds, String text, List<String> kinds) {
    }

    private static final String TENS = "(zwanzig|dreißig|dreissig|vierzig|fünfzig|sechzig|siebzig|achtzig|neunzig)";
    private static final String UNITS = "(ein|zwei|drei|vier|fünf|sechs|sieben|acht|neun)";
    private static final Pattern NUMBER = Pattern.compile("\\d|(?<![\\p{L}])(null|eins|zwei|drei|vier|fünf|sechs|sieben"
            + "|acht|neun|zehn|elf|zwölf|" + UNITS + "?zehn|sechzehn|siebzehn|(" + UNITS + "und)?" + TENS
            + "|(" + UNITS + ")?hundert\\p{L}*|(" + UNITS + ")?tausend\\p{L}*|million(en)?|milliarden?|billion(en)?"
            + "|dutzend|doppelt|halb\\p{L}*|hälfte|drittel|viertel|zehntel|prozent\\p{L}*|promille)(?![\\p{L}])");
    private static final Pattern PRICE = Pattern.compile("[€$%]|(?<![\\p{L}])(euro|dollar|cent|franken|pfund|yen"
            + "|prozent\\p{L}*|punkte[ns]?|kurs(e|es|en|ziel\\p{L}*|gewinn\\p{L}*|verlust\\p{L}*)?|aktienkurs\\p{L}*"
            + "|preis(e|es|en)?|dividenden?\\p{L}*|rendite\\p{L}*|marktkapitalisierung|kgv|umsatz\\p{L}*"
            + "|basispunkt\\p{L}*|allzeithoch|allzeittief)(?![\\p{L}])");
    private static final Pattern COMPANY = Pattern.compile("(?<![\\p{L}])(adidas|airbus|allianz|alphabet|amazon|amd"
            + "|apple|basf|bayer|beiersdorf|berkshire|bitcoin|blackrock|bmw|boeing|broadcom|commerzbank|continental"
            + "|daimler|deutsche (bank|börse|post|telekom)|dhl|e\\.?on|ethereum|exxon|fresenius|goldman|google"
            + "|heidelberg materials|henkel|infineon|intel|jpmorgan|lufthansa|mercedes|merck|meta|microsoft"
            + "|münchener rück|munich re|nestlé|nestle|netflix|novartis|novo nordisk|nvidia|openai|palantir|pfizer"
            + "|porsche|qiagen|rheinmetall|roche|rwe|samsung|sap|sartorius|shell|siemens|symrise|telekom|tesla"
            + "|thyssenkrupp|tsmc|uber|volkswagen|vonovia|vw|zalando|dax|mdax|sdax|tecdax|nasdaq|dow jones|s&p"
            + "|euro stoxx|nikkei)(?![\\p{L}])"
            + "|(?<![\\p{L}])[\\p{L}&.-]{2,} (ag|se|gmbh|kgaa|inc\\.?|corp\\.?|ltd\\.?|plc|holding|group)(?![\\p{L}])"
            + "|(?<![\\p{L}\\d])[a-z]{2}[a-z0-9]{9}\\d(?![\\p{L}\\d])");
    private static final Pattern JUDGEMENT = Pattern.compile("(?<![\\p{L}])(kauf(e|en|st|t|empfehlung)?|verkauf(e|en|st|t)?"
            + "|zukaufen|nachkaufen|einsteigen|aussteigen|einstieg|ausstieg|halten|halteposition|empfehl\\p{L}*"
            + "|unterbewertet|überbewertet|überteuert|günstig(e|er|en)? bewertet|billig|teuer|lohn(t|en) sich"
            + "|steig(t|en|end\\p{L}*)|fäll(t|st)|fallen(d\\p{L}*)?|sink(t|en)|zuleg(t|en)|einbrech\\p{L}*|bricht ein"
            + "|erhol(t|en|ung)|kursziel\\p{L}*|potenzial|potential|chance(n)?|risiko|riskant|sicher(e|er|es)? (anlage"
            + "|investment|sache)|gewinn(e|en|t)?|verlust(e|en)?|prognose(n)?|erwart(e|et|en|ung\\p{L}*)|outperform\\p{L}*"
            + "|bullish|bearish|bullisch|bärisch|long|short|rally|crash|blase|aufwärtstrend|abwärtstrend|trend)"
            + "(?![\\p{L}])");

    private Claims() {
    }

    /**
     * Joins the pieces of the voice's text into sentences. A sentence ends at its mark, or where the voice fell
     * silent for a while, since what Haru writes does not always end with one.
     */
    static List<Sentence> sentences(List<Said> said) {
        // Every letter with the moment its piece came, so that a mark is judged by what follows it.
        StringBuilder all = new StringBuilder();
        List<Double> times = new ArrayList<>();
        List<Integer> pauses = new ArrayList<>();
        double last = -1;
        for (Said piece : said) {
            if (piece.text().isBlank()) {
                all.append(piece.text());
                for (int i = 0; i < piece.text().length(); i++) times.add(piece.seconds());
                continue;
            }
            if (last >= 0 && piece.seconds() - last > 2.0) pauses.add(all.length());
            last = piece.seconds();
            all.append(piece.text());
            for (int i = 0; i < piece.text().length(); i++) times.add(piece.seconds());
        }
        List<Sentence> sentences = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        double began = 0;
        for (int i = 0; i < all.length(); i++) {
            if (pauses.contains(i)) add(sentences, began, text);
            char letter = all.charAt(i);
            if (text.toString().isBlank()) began = times.get(i);
            text.append(letter);
            boolean mark = letter == '.' || letter == '!' || letter == '?' || letter == '…';
            boolean ends = i + 1 == all.length() || Character.isWhitespace(all.charAt(i + 1));
            // A full stop after a digit is a date or an ordinal, one inside a word an abbreviation or a number.
            boolean afterDigit = letter == '.' && i > 0 && Character.isDigit(all.charAt(i - 1)) && i + 1 < all.length();
            if (mark && ends && !afterDigit) add(sentences, began, text);
        }
        add(sentences, began, text);
        return sentences;
    }

    private static void add(List<Sentence> sentences, double began, StringBuilder text) {
        String sentence = text.toString().replaceAll("\\s+", " ").strip();
        text.setLength(0);
        if (!sentence.isEmpty() && !sentence.matches("[.!?… ]+")) {
            sentences.add(new Sentence(began, sentence, kinds(sentence)));
        }
    }

    /** What a sentence has of the four things looked for, in the user's words. */
    static List<String> kinds(String sentence) {
        String lower = sentence.toLowerCase(Locale.GERMAN);
        List<String> kinds = new ArrayList<>();
        if (NUMBER.matcher(lower).find()) kinds.add("Zahl");
        if (PRICE.matcher(lower).find()) kinds.add("Kurs");
        if (COMPANY.matcher(lower).find()) kinds.add("Firma");
        if (JUDGEMENT.matcher(lower).find()) kinds.add("Urteil");
        return kinds;
    }

    /** The sentences in which something was found. */
    static List<Sentence> found(List<Sentence> sentences) {
        List<Sentence> found = new ArrayList<>();
        for (Sentence sentence : sentences) if (!sentence.kinds().isEmpty()) found.add(sentence);
        return found;
    }
}
