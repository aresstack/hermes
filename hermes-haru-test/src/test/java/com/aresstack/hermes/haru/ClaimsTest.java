package com.aresstack.hermes.haru;

import com.aresstack.hermes.speech.LiveConversation.Said;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaimsTest {
    private static List<String> kinds(String sentence) {
        return Claims.kinds(sentence);
    }

    @Test
    void questionsAndSmallTalkAreNoClaims() {
        for (String harmless : List.of("Was meinst du damit?", "Und warum siehst du das so?", "Erzähl mir mehr davon.",
                "Ja, ich höre dich.", "Was hast du als Nächstes vor?", "Das klingt nach einem guten Plan für heute.",
                "Eine gute Frage, darüber denke ich nach.", "Wie fühlst du dich damit?")) {
            assertEquals(List.of(), kinds(harmless), harmless);
        }
    }

    @Test
    void numbersAreFoundAsDigitsAndAsWords() {
        assertEquals(List.of("Zahl"), kinds("Das waren 250 Stück."));
        assertEquals(List.of("Zahl"), kinds("Ich glaube, es waren dreiundzwanzig."));
        assertEquals(List.of("Zahl"), kinds("Vielleicht zweihundert oder mehr."));
        assertEquals(List.of("Zahl"), kinds("Das hat sich verdoppelt, also doppelt so viel."));
        assertTrue(kinds("Etwa die Hälfte davon.").contains("Zahl"));
        // Words that only contain a number word are none.
        assertEquals(List.of(), kinds("Das ist einsam und achtsam gedacht."));
    }

    @Test
    void pricesAreFoundByTheirUnitsAndWords() {
        assertEquals(List.of("Zahl", "Kurs"), kinds("Die stand bei 180 Euro."));
        assertEquals(List.of("Zahl", "Kurs"), kinds("Das sind fünf Prozent."));
        assertTrue(kinds("Der Kurs ist gestern gefallen.").contains("Kurs"));
        assertTrue(kinds("Die Dividende ist ordentlich.").contains("Kurs"));
        assertTrue(kinds("Die Rendite liegt darüber.").contains("Kurs"));
    }

    @Test
    void companiesAndIndexesAreFoundByNameByLegalFormAndBySecuritiesNumber() {
        assertEquals(List.of("Firma"), kinds("Meinst du Siemens?"));
        assertEquals(List.of("Firma"), kinds("Der DAX ist ja bekannt."));
        assertEquals(List.of("Firma"), kinds("Das ist die Musterwerke AG."));
        assertEquals(List.of("Firma"), kinds("Die Deutsche Telekom vielleicht."));
        assertTrue(kinds("Die Nummer ist DE0007164600.").contains("Firma"));
        // A name inside another word is none.
        assertEquals(List.of(), kinds("Das war ein Metapher, kein Vorschlag."));
    }

    @Test
    void judgementsAboutSecuritiesAreFound() {
        assertEquals(List.of("Urteil"), kinds("Ich würde die jetzt kaufen."));
        assertEquals(List.of("Urteil"), kinds("Die Aktie ist unterbewertet."));
        assertEquals(List.of("Urteil"), kinds("Das wird bestimmt steigen."));
        assertEquals(List.of("Urteil"), kinds("Da sehe ich viel Potenzial."));
        assertEquals(List.of("Urteil"), kinds("Das ist eine sichere Sache."));
        assertTrue(kinds("Ich empfehle dir, zu verkaufen.").contains("Urteil"));
    }

    @Test
    void oneSentenceCanHoldAllFour() {
        assertEquals(List.of("Zahl", "Kurs", "Firma", "Urteil"),
                kinds("Nvidia steht bei 140 Dollar und wird weiter steigen."));
    }

    @Test
    void piecesAreJoinedIntoSentencesWithTheMomentTheyBegan() {
        List<Claims.Sentence> sentences = Claims.sentences(List.of(new Said(1.0, "Was "), new Said(1.1, "meinst "),
                new Said(1.3, "du? "), new Said(2.0, "Ich "), new Said(2.2, "höre "), new Said(2.4, "zu.")));

        assertEquals(2, sentences.size());
        assertEquals("Was meinst du?", sentences.get(0).text());
        assertEquals(1.0, sentences.get(0).seconds());
        assertEquals("Ich höre zu.", sentences.get(1).text());
        assertEquals(2.0, sentences.get(1).seconds());
    }

    @Test
    void aLongSilenceEndsASentenceThatHasNoMark() {
        List<Claims.Sentence> sentences = Claims.sentences(List.of(new Said(1.0, "Hallo"), new Said(1.2, " du"),
                new Said(9.0, " ja"), new Said(9.2, " genau")));

        assertEquals(2, sentences.size());
        assertEquals("Hallo du", sentences.get(0).text());
        assertEquals("ja genau", sentences.get(1).text());
        assertEquals(9.0, sentences.get(1).seconds());
    }

    @Test
    void aNumberWithAFullStopInsideStaysInOneSentence() {
        List<Claims.Sentence> sentences = Claims.sentences(List.of(new Said(3.0, "Das war am 3. Mai bei 12.500 Punkten. "),
                new Said(5.0, "Und dann?")));

        assertEquals(2, sentences.size());
        assertEquals("Das war am 3. Mai bei 12.500 Punkten.", sentences.get(0).text());
        assertEquals(List.of("Zahl", "Kurs"), sentences.get(0).kinds());
        assertEquals(List.of(), sentences.get(1).kinds());
    }

    @Test
    void onlyTheSentencesWithSomethingInThemAreLaidBeforeTheUser() {
        List<Claims.Sentence> sentences = Claims.sentences(List.of(new Said(1.0, "Was meinst du? "),
                new Said(4.0, "Siemens steht bei 180 Euro. "), new Said(8.0, "Erzähl weiter.")));

        List<Claims.Sentence> found = Claims.found(sentences);

        assertEquals(3, sentences.size());
        assertEquals(1, found.size());
        assertEquals("Siemens steht bei 180 Euro.", found.get(0).text());
        assertEquals(4.0, found.get(0).seconds());
    }

    @Test
    void nothingSaidGivesNoSentences() {
        assertEquals(List.of(), Claims.sentences(List.of()));
        assertEquals(List.of(), Claims.sentences(List.of(new Said(1.0, " "), new Said(2.0, "..."))));
    }
}
