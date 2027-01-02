package com.aresstack.hermes.speech;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * A voice that holds a conversation by itself: it hears the microphone and speaks at the same time, frame by frame,
 * instead of answering finished utterances. Haru ({@link HaruVoice}) is the first one; a better model of this kind
 * takes its place behind this interface.
 *
 * <p>As with the speech generators ({@link Generator}), nothing of such a voice is fetched or loaded until the user
 * asks for it: {@link #install()} fetches and checks, {@link #begin} loads the model onto the graphics card, and
 * closing the conversation frees it again.</p>
 */
public interface ConversationVoice extends AutoCloseable {
    /**
     * Who the voice is in a conversation. Every field may be null or empty; a card with no field set leaves the
     * model to speak as it will.
     *
     * @param name         the voice's own name
     * @param persona      who it is and how it speaks
     * @param gender       {@code female} or {@code male}
     * @param backchannel  how often it gives short signs of listening: {@code low}, {@code mid} or {@code high}
     * @param otherName    the name of the person it talks with
     * @param relationship how the two stand to each other
     * @param situation    where and why they talk
     */
    record Card(String name, String persona, String gender, String backchannel, String otherName,
                String relationship, String situation) {
    }

    /**
     * What a conversation begins with.
     *
     * @param card       who the voice is
     * @param language   the language of the conversation, e.g. {@code de}
     * @param reference  a recording of one speaker whose voice the model takes over, or null for a voice of its own
     * @param maxSeconds the longest the conversation may last; the model reserves its memory for that long
     */
    record Opening(Card card, String language, Path reference, int maxSeconds) {
    }

    /**
     * One frame of the voice.
     *
     * @param sound   its own sound, {@link Conversation#frameSamples()} samples from -1 to 1; silence while muted
     * @param text    what it began to say in this frame, often empty
     * @param audible false when the voice was muted, so that what it said here was not to be heard
     */
    record Frame(float[] sound, String text, boolean audible) {
    }

    /** The name a program uses for this voice, e.g. {@code haru}. */
    String name();

    /** What it is and what it costs, for the user who decides about fetching it. */
    Generator.Offer offer();

    /** Where runtime and model come from, in which version and with which checksums, in the user's language. */
    String origin();

    /** True when everything is on the machine and has passed its check. */
    boolean installed();

    /** What {@link #install()} would still fetch, in bytes. */
    long missingBytes();

    /** Fetches and checks what is missing, in the background; the progress is under {@link #labels()}. */
    void install();

    /** Stops {@link #install()}; what has arrived stays and is continued the next time. */
    void cancel();

    /** The labels of its steps in {@link Downloads}. */
    List<String> labels();

    /** Its state in a few words, in the user's language. */
    String describe();

    /** Whether the voice can speak a text it is given word for word. */
    boolean speaksGivenText();

    /**
     * Loads the model and begins a conversation. Returns when the voice is ready to hear, which takes as long as
     * loading the model does.
     *
     * @throws IOException when the voice cannot start; the message says why, in the user's language
     */
    Conversation begin(Opening opening) throws IOException, InterruptedException;

    /** One conversation. It belongs to the thread that feeds it. */
    interface Conversation extends AutoCloseable {
        /** Samples per second of the sound it takes and gives. */
        int rate();

        /** Samples of one frame. */
        int frameSamples();

        /** The device the model computes on, as its runtime names it. */
        String device();

        /** The voice's first frame, which it gives before it has heard anything. */
        Frame first() throws IOException, InterruptedException;

        /**
         * Gives the voice one frame of the microphone and returns its own frame for it.
         *
         * @param microphone exactly {@link #frameSamples()} samples from -1 to 1
         * @throws IOException when the voice failed or the conversation reached its longest duration
         */
        Frame hear(float[] microphone) throws IOException, InterruptedException;

        /**
         * Mutes or releases the voice's own sound without ending the conversation: muted, it goes on hearing and
         * its frames come back silent and marked as not audible.
         */
        void mute(boolean muted);

        boolean muted();

        /** Ends the conversation and frees the graphics memory. */
        @Override
        void close();
    }

    /** Ends what the voice still runs. */
    @Override
    void close();
}
