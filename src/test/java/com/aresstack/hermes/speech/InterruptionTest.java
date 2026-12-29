package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InterruptionTest {
    private static final String OWN = "Die Europäische Zentralbank lässt die Leitzinsen unverändert. "
            + "Für Anleihen heißt das: Die Renditen bleiben vorerst, wo sie sind.";

    @Test
    void theVoicesOwnWordsFromTheLoudspeakersAreNoInterruption() {
        assertFalse(Interruption.of("die Leitzinsen unverändert. Für Anleihen heißt das", OWN).interrupts());
    }

    @Test
    void ownWordsUnderstoodALittleDifferentlyStillCountAsOwn() {
        // A letter off, an ending cut by the edge of the recording, a compound heard as its parts.
        assertFalse(Interruption.of("Zentralbank lässt die Leitzinssen unveränder. Für Anleihe heisst das, die Rendite", OWN)
                .interrupts());
        assertFalse(Interruption.of("die Leit Zinsen unverändert", OWN).interrupts());
    }

    @Test
    void listeningAlongDoesNotStopTheVoice() {
        assertFalse(Interruption.of("Mhm.", "").interrupts());
        assertFalse(Interruption.of("Ja, genau. Okay.", "").interrupts());
        assertFalse(Interruption.of("die Leitzinsen unverändert. Aha, okay. Für Anleihen", OWN).interrupts());
    }

    @Test
    void whatWhisperInventsForNoiseIsNoInterruption() {
        assertFalse(Interruption.of("Untertitel der Amara.org-Community", "").interrupts());
        assertFalse(Interruption.of("Untertitelung des ZDF, 2020", "").interrupts());
        assertFalse(Interruption.of("[Musik] (Husten) *räuspert sich*", "").interrupts());
        assertFalse(Interruption.of("Vielen Dank fürs Zuschauen!", "").interrupts());
    }

    @Test
    void oneForeignWordAloneIsNotEnough() {
        assertFalse(Interruption.of("die Leitzinsen unverändert Tisch für Anleihen", OWN).interrupts());
    }

    @Test
    void twoWordsOfTheUsersOwnInterrupt() {
        Interruption.Verdict verdict = Interruption.of("lässt die Leitzinsen was heißt das für meine Aktien", OWN);

        assertTrue(verdict.interrupts());
        assertTrue(verdict.words().contains("aktien"), verdict.words().toString());
    }

    @Test
    void aWordThatAsksToStopIsEnoughByItself() {
        assertTrue(Interruption.of("die Leitzinsen unverändert. Stopp!", OWN).interrupts());
        assertTrue(Interruption.of("Warte mal.", "").interrupts());
        assertTrue(Interruption.of("Moment.", "").interrupts());
    }

    @Test
    void aStopWordTheVoiceIsSayingItselfDoesNotStopIt() {
        assertFalse(Interruption.of("im Moment", "Die Renditen bleiben im Moment, wo sie sind.").interrupts());
    }

    @Test
    void numbersNeverCountBecauseTheyAreWrittenInManyWays() {
        assertFalse(Interruption.of("bei 3,5 % und 18.000", "Die Rendite liegt bei dreieinhalb Prozent.").interrupts());
    }

    @Test
    void theTurnIsFreedFromTheVoicesWordsRecordedBeforeIt() {
        assertEquals("Was heißt das für meine Aktien?",
                Interruption.withoutOwn("die Leitzinsen unverändert. Was heißt das für meine Aktien?", OWN));
    }

    @Test
    void aTurnThatMerelySharesAWordOrTwoWithTheVoiceStaysWhole() {
        assertEquals("Die Renditen? Welche denn?", Interruption.withoutOwn("Die Renditen? Welche denn?", OWN));
        assertEquals("Und der Dow?", Interruption.withoutOwn("Und der Dow?", ""));
    }
}
