package com.aresstack.hermes.haru;

import com.aresstack.hermes.speech.ConversationVoice.Card;
import com.aresstack.hermes.speech.Downloads;
import com.aresstack.hermes.speech.HaruVoice;
import com.aresstack.hermes.speech.LiveConversation;
import com.aresstack.hermes.speech.LiveLoudspeaker;
import com.aresstack.hermes.speech.LiveMicrophone;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.WindowConstants;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The trial's window: fetch Haru, set what a conversation begins with, hold the conversation, read the report.
 * What needs explaining stands in the tooltips, and the two moments that need a yes (fetching several gigabytes,
 * opening the microphone) ask for it with what the user has to know.
 */
final class ProbeWindow {
    /** A language Haru speaks, under the name the user reads. */
    private record Language(String code, String name) {
        @Override
        public String toString() {
            return name;
        }
    }

    /** A value of a card's field with the word the user reads for it. */
    private record Choice(String value, String name) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static final Language[] LANGUAGES = {new Language("de", "Deutsch"), new Language("en", "Englisch"),
            new Language("es", "Spanisch"), new Language("pt", "Portugiesisch"), new Language("fr", "Französisch"),
            new Language("zh", "Chinesisch"), new Language("ja", "Japanisch"), new Language("ru", "Russisch"),
            new Language("ko", "Koreanisch")};
    private static final Choice[] GENDERS = {new Choice("", "offen"), new Choice("female", "weiblich"),
            new Choice("male", "männlich")};
    private static final Choice[] BACKCHANNELS = {new Choice("", "offen"), new Choice("low", "selten"),
            new Choice("mid", "mittel"), new Choice("high", "häufig")};

    private final Path hermes;
    private final Downloads downloads = new Downloads();
    private HaruVoice haru;

    private final JFrame frame = new JFrame("Haru");
    private final JLabel files = new JLabel();
    private final JProgressBar progress = new JProgressBar(0, 1000);
    private final JButton load = new JButton("Laden");
    private final JButton place = new JButton("Ablageort");
    private final JComboBox<Language> language = new JComboBox<>(LANGUAGES);
    private final JComboBox<Cards.Preset> card = new JComboBox<>(Cards.ALL.toArray(new Cards.Preset[0]));
    private final JSpinner maxSeconds = new JSpinner(new SpinnerNumberModel(900, 10, 3600, 30));
    private final JComboBox<Choice> microphone = new JComboBox<>();
    private final JComboBox<Choice> output = new JComboBox<>();
    private final JTextField reference = new JTextField(10);
    private final JButton choose = new JButton("Wählen");
    private final JButton clear = new JButton("Leeren");
    private final JTextField name = new JTextField(10);
    private final JComboBox<Choice> gender = new JComboBox<>(GENDERS);
    private final JComboBox<Choice> backchannel = new JComboBox<>(BACKCHANNELS);
    private final JTextField otherName = new JTextField(10);
    private final JTextField relationship = new JTextField(20);
    private final JTextField situation = new JTextField(20);
    private final JTextArea persona = new JTextArea(4, 20);
    private final JButton talk = new JButton("Beginnen");
    private final JLabel state = new JLabel(" ");
    private final JButton open = new JButton("Ordner");
    private final JTextArea text = new JTextArea(12, 20);

    private Path referenceFile;
    private Path lastFolder;
    private volatile Thread talking;
    private volatile boolean ending;
    private volatile boolean loading;

    private ProbeWindow(Path hermes) {
        this.hermes = hermes;
        this.haru = new HaruVoice(HaruVoice.place(hermes), downloads);
    }

    static void open(Path hermes) {
        SwingUtilities.invokeLater(() -> {
            // The window has no console beside it, so a defect shows itself here instead of vanishing.
            Thread.setDefaultUncaughtExceptionHandler((thread, defect) -> SwingUtilities.invokeLater(() ->
                    JOptionPane.showMessageDialog(null, "Fehler im Programm: " + defect, "Haru",
                            JOptionPane.ERROR_MESSAGE)));
            ProbeWindow window = new ProbeWindow(hermes);
            window.build();
            window.frame.setVisible(true);
        });
    }

    /**
     * Builds the window without showing it and says what it holds: its size, the devices it offers, and every
     * label or button that has less room than its text needs. For a look at it where nobody sits at the screen.
     */
    static String check(Path hermes) throws Exception {
        StringBuilder found = new StringBuilder();
        SwingUtilities.invokeAndWait(() -> {
            ProbeWindow window = new ProbeWindow(hermes);
            window.build();
            window.frame.addNotify();
            window.frame.validate();
            found.append("Fenster: ").append(window.frame.getWidth()).append(" x ").append(window.frame.getHeight())
                    .append(", Aussehen: ").append(UIManager.getLookAndFeel().getName()).append('\n');
            found.append("Zustand: ").append(window.files.getText()).append('\n');
            found.append("Mikrofon: ").append(items(window.microphone)).append('\n');
            found.append("Ausgabe: ").append(items(window.output)).append('\n');
            List<String> cut = new ArrayList<>();
            cut(window.frame.getContentPane(), cut);
            found.append("Zu wenig Platz: ").append(cut.isEmpty() ? "nirgends" : String.join("; ", cut)).append('\n');
            window.frame.dispose();
        });
        return found.toString();
    }

    private static String items(JComboBox<Choice> box) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < box.getItemCount(); i++) names.add(box.getItemAt(i).name());
        return String.join("; ", names);
    }

    /** Collects the labels, buttons and dropdowns that are narrower or lower than they want to be. */
    private static void cut(Container container, List<String> cut) {
        for (Component part : container.getComponents()) {
            if (part instanceof JLabel || part instanceof JButton || part instanceof JComboBox<?>) {
                Dimension wants = part.getPreferredSize();
                String name = part instanceof JLabel label ? label.getText()
                        : part instanceof JButton button ? button.getText() : "Auswahl";
                // The arrows of a spinner or a scroll bar are buttons without a word; they are not looked at.
                boolean looked = part.isVisible() && name != null && !name.isBlank();
                if (looked && (part.getWidth() < wants.width || part.getHeight() < wants.height)) {
                    cut.add(name + " (" + part.getWidth() + " x " + part.getHeight() + " statt " + wants.width
                            + " x " + wants.height + ")");
                }
            } else if (part instanceof Container inner) {
                cut(inner, cut);
            }
        }
    }

    private void build() {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            SwingUtilities.updateComponentTreeUI(frame);
            for (JComponent part : List.of(files, progress, load, place, language, card, maxSeconds, microphone,
                    output, reference, choose, clear, name, gender, backchannel, otherName, relationship, situation,
                    persona, talk, state, open, text)) {
                SwingUtilities.updateComponentTreeUI(part);
            }
        } catch (Exception keepTheUsualLook) {
            // The window works in any look.
        }
        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setBorder(BorderFactory.createEmptyBorder(10, 10, 6, 10));
        top.add(filesRow());
        top.add(Box.createVerticalStrut(8));
        top.add(settings());
        top.add(Box.createVerticalStrut(8));
        top.add(talkRow());

        text.setEditable(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setFont(state.getFont().deriveFont(Font.PLAIN, 14f));
        text.setMargin(new Insets(6, 8, 6, 8));
        JScrollPane scroll = new JScrollPane(text);
        scroll.setBorder(BorderFactory.createEmptyBorder(0, 10, 10, 10));

        frame.setLayout(new BorderLayout());
        frame.add(top, BorderLayout.NORTH);
        frame.add(scroll, BorderLayout.CENTER);
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent event) {
                close();
            }
        });
        fill(Cards.FREE);
        card.addActionListener(event -> fill((Cards.Preset) card.getSelectedItem()));
        load.addActionListener(event -> loadOrCancel());
        place.addActionListener(event -> choosePlace());
        choose.addActionListener(event -> chooseReference());
        clear.addActionListener(event -> {
            referenceFile = null;
            refresh();
        });
        talk.addActionListener(event -> beginOrEnd());
        open.addActionListener(event -> openFolder());
        new Timer(400, event -> refresh()).start();
        refresh();
        frame.pack();
        Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
        frame.setSize(Math.min(1100, screen.width - 40), Math.min(820, screen.height - 80));
        frame.setMinimumSize(new Dimension(900, 560));
        frame.setLocationRelativeTo(null);
    }

    private JComponent filesRow() {
        JPanel row = new JPanel();
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        progress.setStringPainted(true);
        progress.setMaximumSize(new Dimension(260, 22));
        place.setToolTipText("Ordner für Laufzeit, Modell, Aufnahmen und Berichte; er muss nicht auf Laufwerk C liegen");
        row.add(files);
        row.add(Box.createHorizontalGlue());
        row.add(Box.createHorizontalStrut(10));
        row.add(progress);
        row.add(Box.createHorizontalStrut(8));
        row.add(load);
        row.add(Box.createHorizontalStrut(6));
        row.add(place);
        return row;
    }

    private JComponent settings() {
        JPanel grid = new JPanel(new GridBagLayout());
        GridBagConstraints at = new GridBagConstraints();
        at.insets = new Insets(2, 0, 2, 8);
        at.anchor = GridBagConstraints.WEST;
        at.fill = GridBagConstraints.HORIZONTAL;

        maxSeconds.setToolTipText("Höchstdauer in Sekunden: So lange hält Haru Grafikspeicher für das Gespräch frei. "
                + "Reicht er nicht, sagt das Programm es; die Grenze wird nicht von selbst gesenkt.");
        reference.setEditable(false);
        reference.setToolTipText("Aufnahme einer Person, 3 Sekunden bis 3 Minuten, deren Stimme Haru übernimmt. "
                + "Ohne Aufnahme spricht Haru mit einer eigenen Stimme.");
        card.setToolTipText("Wer Haru im Gespräch ist. Die Felder darunter lassen sich ändern.");
        backchannel.setToolTipText("Wie oft Haru kurze Zeichen des Zuhörens gibt, etwa „mhm“");
        otherName.setToolTipText("Wie Haru ihr Gegenüber nennt");
        persona.setLineWrap(true);
        persona.setWrapStyleWord(true);
        persona.setToolTipText("Wer Haru ist und wie sie spricht, in der Sprache des Gesprächs");

        devices(microphone, LiveMicrophone.devices());
        devices(output, LiveLoudspeaker.devices());
        microphone.setToolTipText("Das Mikrofon, das Haru hört; es ist nur während des Gesprächs offen");
        output.setToolTipText("Das Gerät, auf dem Haru zu hören ist: für den ersten Versuch der Kopfhörer");

        int row = 0;
        add(grid, at, 0, row, 1, "Sprache", language);
        add(grid, at, 2, row, 1, "Karte", card);
        add(grid, at, 4, row++, 1, "Höchstdauer", maxSeconds);
        add(grid, at, 0, row, 1, "Mikrofon", microphone);
        add(grid, at, 2, row, 1, "Ausgabe", output);
        JPanel voice = new JPanel();
        voice.setLayout(new BoxLayout(voice, BoxLayout.X_AXIS));
        voice.add(reference);
        voice.add(Box.createHorizontalStrut(6));
        voice.add(choose);
        voice.add(Box.createHorizontalStrut(6));
        voice.add(clear);
        add(grid, at, 4, row++, 1, "Referenzaufnahme", voice);
        add(grid, at, 0, row, 1, "Name", name);
        add(grid, at, 2, row, 1, "Geschlecht", gender);
        add(grid, at, 4, row++, 1, "Rückmeldungen", backchannel);
        add(grid, at, 0, row, 1, "Gegenüber", otherName);
        add(grid, at, 2, row++, 3, "Verhältnis", relationship);
        add(grid, at, 0, row++, 5, "Situation", situation);
        add(grid, at, 0, row, 5, "Persona", new JScrollPane(persona));
        return grid;
    }

    /** The system's own device first, then every device by its name. */
    private static void devices(JComboBox<Choice> box, List<String> names) {
        box.addItem(new Choice("", "Standardgerät"));
        // Windows cuts the names of its output devices to 31 letters; the dots say that there is more.
        for (String name : names) box.addItem(new Choice(name, name.length() == 31 ? name + "…" : name));
        // A long device name must not push the other fields out of the window.
        box.setPrototypeDisplayValue(new Choice("", "Lautsprecher (Sound Blaster AE-7)"));
    }

    /** A label and its field, the field as wide as {@code width} columns of the grid. */
    private static void add(JPanel grid, GridBagConstraints at, int column, int row, int width, String label,
                            JComponent field) {
        at.gridx = column;
        at.gridy = row;
        at.gridwidth = 1;
        at.weightx = 0;
        grid.add(new JLabel(label), at);
        at.gridx = column + 1;
        at.gridwidth = width;
        at.weightx = 1;
        grid.add(field, at);
    }

    private JComponent talkRow() {
        JPanel row = new JPanel();
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        open.setToolTipText("Aufnahmen und Bericht des letzten Gesprächs");
        row.add(talk);
        row.add(Box.createHorizontalStrut(10));
        row.add(state);
        row.add(Box.createHorizontalGlue());
        row.add(open);
        return row;
    }

    /** Puts a card into the fields. */
    private void fill(Cards.Preset preset) {
        Card fields = preset.card();
        name.setText(fields.name());
        persona.setText(fields.persona());
        persona.setCaretPosition(0);
        select(gender, fields.gender());
        select(backchannel, fields.backchannel());
        otherName.setText(fields.otherName());
        relationship.setText(fields.relationship());
        situation.setText(fields.situation());
    }

    private static void select(JComboBox<Choice> box, String value) {
        for (int i = 0; i < box.getItemCount(); i++) {
            if (box.getItemAt(i).value().equals(value == null ? "" : value)) box.setSelectedIndex(i);
        }
    }

    /** The card as it stands in the fields, under the name of the one it began as. */
    private Cards.Preset cardNow() {
        Cards.Preset preset = (Cards.Preset) card.getSelectedItem();
        Card fields = new Card(name.getText(), persona.getText(), ((Choice) gender.getSelectedItem()).value(),
                ((Choice) backchannel.getSelectedItem()).value(), otherName.getText(), relationship.getText(),
                situation.getText());
        return fields.equals(preset.card()) ? preset : new Cards.Preset(preset.title() + ", geändert", fields);
    }

    /** Shows what is on the machine and what is being fetched, and allows what is possible now. */
    private void refresh() {
        boolean busy = talking != null;
        boolean installing = haru.installing();
        boolean installed = !installing && haru.installed();
        files.setText(installing ? "Haru wird geladen" : haru.describe());
        load.setText(installing ? "Abbrechen" : "Laden");
        load.setEnabled(installing || (!installed && !busy));
        load.setToolTipText(installed ? "Alles ist auf dem Rechner und geprüft" : haru.offer().download());
        place.setEnabled(!installing && !busy);
        progress.setVisible(installing);
        if (installing) {
            String shown = "";
            Downloads.State step = null;
            for (String label : haru.labels()) {
                Downloads.State one = downloads.state(label);
                if (one != null && !one.finished()) {
                    shown = label;
                    step = one;
                    break;
                }
            }
            if (step != null && step.total() > 0) {
                progress.setIndeterminate(false);
                progress.setValue((int) (step.done() * 1000 / step.total()));
                progress.setString(shown + ": " + megabytes(step.done()) + " von " + megabytes(step.total()));
            } else {
                progress.setIndeterminate(true);
                progress.setString(shown);
            }
        }
        reference.setText(referenceFile == null ? "" : referenceFile.getFileName().toString());
        clear.setEnabled(referenceFile != null && !busy);
        for (JComponent field : List.of(language, card, maxSeconds, microphone, output, choose, name, gender,
                backchannel, otherName, relationship, situation, persona)) {
            field.setEnabled(!busy);
        }
        talk.setText(busy ? "Beenden" : "Beginnen");
        talk.setEnabled(busy ? !ending : installed);
        talk.setToolTipText(installed ? null : "Erst wenn Haru geladen und geprüft ist");
        open.setEnabled(lastFolder != null);
    }

    private void loadOrCancel() {
        if (haru.installing()) {
            haru.cancel();
            return;
        }
        long free = -1;
        try {
            Path folder = haru.folder();
            while (folder != null && !Files.isDirectory(folder)) folder = folder.getParent();
            if (folder != null) free = Files.getFileStore(folder).getUsableSpace();
        } catch (IOException unknown) {
            // Then the question goes without it; the fetching itself checks the room again.
        }
        String question = haru.origin() + "\n\nNoch zu laden: " + megabytes(haru.missingBytes())
                + (free < 0 ? "" : "\nFrei am Ablageort: " + megabytes(free));
        if (ask(question, "Haru laden", "Laden")) haru.install();
    }

    private void choosePlace() {
        JFileChooser chooser = new JFileChooser(haru.folder().getParent() == null ? null : haru.folder().getParent().toFile());
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle("Ablageort für Haru");
        if (chooser.showDialog(frame, "Wählen") != JFileChooser.APPROVE_OPTION) return;
        try {
            Path chosen = chooser.getSelectedFile().toPath();
            HaruVoice.place(hermes, chosen);
            haru = new HaruVoice(HaruVoice.place(hermes), downloads);
            refresh();
        } catch (IOException | RuntimeException failed) {
            JOptionPane.showMessageDialog(frame, "Der Ablageort ließ sich nicht merken: " + failed.getMessage(),
                    "Haru", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void chooseReference() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileFilter(new FileNameExtensionFilter("Aufnahme (WAV)", "wav"));
        chooser.setDialogTitle("Referenzaufnahme");
        if (chooser.showDialog(frame, "Wählen") != JFileChooser.APPROVE_OPTION) return;
        referenceFile = chooser.getSelectedFile().toPath();
        refresh();
    }

    private void beginOrEnd() {
        if (talking != null) {
            ending = true;
            // While the model loads there is no frame to end at; ending the voice ends the loading.
            if (loading) haru.close();
            state.setText("Gespräch wird beendet");
            refresh();
            return;
        }
        Session.Setup setup = new Session.Setup(((Language) language.getSelectedItem()).code(), cardNow(),
                referenceFile, (Integer) maxSeconds.getValue());
        Path folder = Session.folder(haru);
        HaruVoice voice = haru;
        String heard = ((Choice) microphone.getSelectedItem()).value();
        String played = ((Choice) output.getSelectedItem()).value();
        ending = false;
        loading = true;
        state.setText("Grafikspeicher wird geprüft");
        Thread thread = new Thread(() -> {
            String shortage = Session.shortage(voice, setup.maxSeconds());
            boolean[] yes = new boolean[1];
            try {
                SwingUtilities.invokeAndWait(() -> yes[0] = ask(
                        "Bitte Kopfhörer aufsetzen. Über Lautsprecher könnte Haru sich selbst hören:\n"
                                + "Die Echo-Unterdrückung ist mit Haru noch nicht erprobt.\n\n"
                                + "Das Mikrofon ist offen, bis das Gespräch endet.\n"
                                + "Aufnahmen und Bericht: " + folder
                                + (shortage == null ? "" : "\n\n" + wrapped(shortage)), "Gespräch mit Haru", "Beginnen"));
            } catch (Exception interrupted) {
                yes[0] = false;
            }
            Session.Outcome outcome = null;
            if (yes[0] && !ending) {
                SwingUtilities.invokeLater(() -> text.setText(""));
                outcome = Session.run(voice, setup, sound(heard, played), folder, () -> ending, watcher());
            }
            Session.Outcome done = outcome;
            SwingUtilities.invokeLater(() -> {
                talking = null;
                loading = false;
                if (done != null) {
                    lastFolder = done.folder();
                    text.setText(done.report());
                    text.setCaretPosition(0);
                } else {
                    state.setText(" ");
                }
                refresh();
            });
        }, "hermes-haru-conversation");
        thread.setDaemon(true);
        talking = thread;
        refresh();
        thread.start();
    }

    /**
     * The real microphone and the real output, each open for this conversation only.
     *
     * @param heard  the microphone's name, empty for the system's own
     * @param played the output device's name, empty for the system's own
     */
    private static Session.Sound sound(String heard, String played) {
        return new Session.Sound() {
            @Override
            public LiveConversation.Source source(int rate) throws Exception {
                return LiveMicrophone.open(heard.isEmpty() ? null : heard, rate);
            }

            @Override
            public LiveConversation.Sink sink(int rate) throws Exception {
                return LiveLoudspeaker.open(played, rate);
            }
        };
    }

    private Session.Watcher watcher() {
        return new Session.Watcher() {
            private double slowest;
            private int frames;

            @Override
            public void state(String now) {
                loading = now.startsWith("Haru wird geladen");
                SwingUtilities.invokeLater(() -> state.setText(now));
            }

            @Override
            public void opened(String devices) {
                SwingUtilities.invokeLater(() -> text.setText(devices + "\n\n"));
            }

            @Override
            public void frame(double seconds, String said, double millis) {
                slowest = Math.max(slowest, millis);
                boolean show = ++frames % 8 == 0;
                if (said.isEmpty() && !show) return;
                double worst = slowest;
                SwingUtilities.invokeLater(() -> {
                    if (!said.isEmpty()) {
                        text.append(said);
                        text.setCaretPosition(text.getDocument().getLength());
                    }
                    if (show) {
                        state.setText(String.format(Locale.GERMANY, "Gespräch läuft %s · %.0f ms je Takt, längster %.0f ms",
                                Session.clock(seconds), millis, worst));
                    }
                });
            }
        };
    }

    private void openFolder() {
        try {
            Desktop.getDesktop().open(lastFolder.toFile());
        } catch (IOException | RuntimeException failed) {
            JOptionPane.showMessageDialog(frame, "Der Ordner ließ sich nicht öffnen: " + lastFolder, "Haru",
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    /** Ends what runs, so that microphone, loudspeaker and graphics memory are free, and closes the program. */
    private void close() {
        ending = true;
        haru.cancel();
        Thread thread = talking;
        if (thread != null) {
            if (loading) haru.close();
            state.setText("Gespräch wird beendet");
            new Thread(() -> {
                try {
                    thread.join(15_000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                haru.close();
                System.exit(0);
            }, "hermes-haru-close").start();
            return;
        }
        haru.close();
        System.exit(0);
    }

    /** Asks with the two answers named by what they do. */
    private boolean ask(String question, String title, String yes) {
        Object[] answers = {yes, "Abbrechen"};
        return JOptionPane.showOptionDialog(frame, question, title, JOptionPane.DEFAULT_OPTION,
                JOptionPane.QUESTION_MESSAGE, null, answers, answers[0]) == 0;
    }

    /** Long lines broken for a dialog. */
    private static String wrapped(String line) {
        StringBuilder wrapped = new StringBuilder();
        int column = 0;
        for (String word : line.split(" ")) {
            if (column + word.length() > 90) {
                wrapped.append('\n');
                column = 0;
            }
            wrapped.append(word).append(' ');
            column += word.length() + 1;
        }
        return wrapped.toString().strip();
    }

    private static String megabytes(long bytes) {
        return String.format(Locale.GERMANY, "%,d MB", Math.round(bytes / 1_000_000.0));
    }
}
