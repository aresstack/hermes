package com.aresstack.hermes.haru;

import com.aresstack.hermes.speech.GraphicsMemory;
import com.aresstack.hermes.speech.LiveConversation;
import com.aresstack.hermes.speech.LiveConversation.Said;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The report of a conversation; the conversation itself needs Haru and is tried on a machine that has it. */
class SessionTest {
    private static final LocalDateTime BEGAN = LocalDateTime.of(2027, 1, 2, 19, 5);
    private static final long GB = 1L << 30;

    private static LiveConversation.Result result(String problem, Said... said) {
        double[] millis = new double[4500];
        Arrays.fill(millis, 71);
        millis[100] = 140;
        return new LiveConversation.Result(4500, 2, 1, millis, 0.6, List.of(said), new float[0], new float[0],
                24_000, 3200 / 24.0, 600.4, problem);
    }

    private static String report(Session.Setup setup, LiveConversation.Result result, String problem) {
        return Session.report(BEGAN, setup, "Vulkan0", "Mikrofon: Microphone (Sound Blaster AE-7), 24000 Hz · Ausgabe: "
                + "Lautsprecher (Sound Blaster AE-7) (Windows-Tonausgabe)", 12.34, new GraphicsMemory.Use(9 * GB, 16 * GB),
                15 * GB, result, problem);
    }

    @Test
    void namesWhatWasSetAndWhatWasMeasured() {
        String report = report(new Session.Setup("de", Cards.FREE, null, 900), result(null), null);

        assertTrue(report.startsWith("Gespräch mit Haru vom 02.01.2027, 19:05 Uhr\n"), report);
        assertTrue(report.contains("Karte: Freies Gespräch · Sprache: de · Höchstdauer: 900 s · Referenzaufnahme: keine\n"), report);
        assertTrue(report.contains("Modell: Haru-4B, 8 Bit, gerechnet auf Vulkan0\n"), report);
        assertTrue(report.contains("Mikrofon: Microphone (Sound Blaster AE-7), 24000 Hz · Ausgabe: Lautsprecher"), report);
        assertTrue(report.contains("Dauer: 10:00, 4500 Takte von je 133 ms\n"), report);
        assertTrue(report.contains("Rechenzeit je Takt: Median 71 ms, 99. Perzentil 71 ms, längster 140 ms; über 133 ms "
                + "lag 1 Takt\n"), report);
        assertTrue(report.contains("Ausgelassene Takte: 2\n"), report);
        assertTrue(report.contains("Lücken in der Ausgabe: 1\n"), report);
        assertTrue(report.contains("Grafikspeicher: höchstens 15,0 GB von 16,0 GB belegt, vor dem Laden 9,0 GB\n"), report);
        assertTrue(report.contains("Modell geladen nach 12,3 s\n"), report);
        assertTrue(report.contains("Erster Ton von Haru: 0,6 s nach Gesprächsbeginn\n"), report);
        assertFalse(report.contains("ABGEBROCHEN"), report);
    }

    @Test
    void laysTheSentencesWithClaimsBeforeTheUserAndKeepsTheWholeTextWithItsTimes() {
        String report = report(new Session.Setup("de", Cards.QUESTIONS, Path.of("stimme.wav"), 900), result(null,
                new Said(12.0, "Was meinst du damit? "), new Said(75.5, "Siemens steht bei 180 Euro. "),
                new Said(130.0, "Und was hast du vor?")), null);

        assertTrue(report.contains("Karte: Nur Rückfragen · Sprache: de · Höchstdauer: 900 s · Referenzaufnahme: stimme.wav"),
                report);
        assertTrue(report.contains("Sätze mit Zahlen, Kursen, Firmennamen oder Urteilen über Wertpapiere: 1 von 3\n"
                + "  [01:15] (Zahl, Kurs, Firma) Siemens steht bei 180 Euro.\n"), report);
        assertTrue(report.contains("Harus Text mit Zeiten\n  [00:12] Was meinst du damit?\n"
                + "  [01:15] Siemens steht bei 180 Euro.\n  [02:10] Und was hast du vor?\n"), report);
    }

    @Test
    void aConversationThatFailedSaysWhyFirst() {
        String report = report(new Session.Setup("de", Cards.FREE, null, 900),
                result("Das Mikrofon liefert seit fünf Sekunden keinen Ton."),
                "Das Mikrofon liefert seit fünf Sekunden keinen Ton.");

        assertTrue(report.contains("\nABGEBROCHEN: Das Mikrofon liefert seit fünf Sekunden keinen Ton.\n\nMesswerte\n"),
                report);
    }

    @Test
    void aConversationThatNeverBeganHasNoMeasurements() {
        String report = Session.report(BEGAN, new Session.Setup("de", Cards.FREE, null, 900), "", "", -1, null, -1,
                null, "Der Grafikspeicher reicht für ein Gespräch von 900 Sekunden nicht. Die Obergrenze wurde nicht "
                        + "gesenkt.");

        assertTrue(report.contains("ABGEBROCHEN: Der Grafikspeicher reicht für ein Gespräch von 900 Sekunden nicht. "
                + "Die Obergrenze wurde nicht gesenkt."), report);
        assertFalse(report.contains("Messwerte"), report);
        assertFalse(report.contains("Modell:"), report);
    }

    @Test
    void saysWhenTheGraphicsMemoryCannotBeMeasured() {
        String report = Session.report(BEGAN, new Session.Setup("de", Cards.FREE, null, 900), "Vulkan0", "", 10, null,
                -1, result(null), null);

        assertTrue(report.contains("Grafikspeicher: nicht messbar (nvidia-smi fehlt)\n"), report);
    }

    @Test
    void writesMinutesAndSeconds() {
        assertEquals("00:00", Session.clock(0.4));
        assertEquals("01:15", Session.clock(75.9));
        assertEquals("15:00", Session.clock(900));
    }

    @Test
    void theShippedCardsAreTheTwoTheTrialNeeds() {
        assertEquals(List.of(Cards.FREE, Cards.QUESTIONS), Cards.ALL);
        assertEquals("Freies Gespräch", Cards.FREE.toString());
        assertEquals("Nur Rückfragen", Cards.QUESTIONS.toString());
        String persona = Cards.QUESTIONS.card().persona();
        assertTrue(persona.contains("stellt nur Rückfragen"), persona);
        assertTrue(persona.contains("keine Zahlen") && persona.contains("keine Kurse")
                && persona.contains("keine Firmennamen") && persona.contains("kein Urteil"), persona);
        for (Cards.Preset preset : Cards.ALL) {
            assertFalse(preset.card().name().isBlank());
            assertFalse(preset.card().persona().isBlank());
            // What the card itself says must not look like a claim of the kind the evaluation searches for.
            assertEquals(List.of(), Claims.kinds(preset.card().name()), preset.title());
        }
    }
}
