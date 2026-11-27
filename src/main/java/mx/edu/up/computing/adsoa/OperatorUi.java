package mx.edu.up.computing.adsoa;

import com.formdev.flatlaf.FlatLightLaf;
import mx.edu.up.computing.ads.AdsService;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Consola clara y compacta: acciones arriba, foliado al centro y bitácora abajo. */
public final class OperatorUi extends JFrame implements OperatorClient.Listener {
    private final OperatorClient client;
    private final JTextField operandA = new JTextField("10", 7);
    private final JTextField operandB = new JTextField("5", 7);
    private final OperationsModel model = new OperationsModel();
    private final JTextArea logs = new JTextArea();
    private final JLabel status = new JLabel();
    private final javax.swing.Timer poller;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    public OperatorUi(OperatorClient client) {
        this.client = client;
        FlatLightLaf.setup();
        setTitle("GUI " + client.name() + " — Foliado (huella " + Huella.corta(client.huella()) + ")");
        setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        setSize(900, 560);
        setMinimumSize(new Dimension(780, 460));
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(new EmptyBorder(10, 12, 10, 12));
        setContentPane(root);
        root.add(controls(), BorderLayout.NORTH);

        JTable table = new JTable(model);
        table.setRowHeight(25);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFillsViewportHeight(true);
        table.getTableHeader().setReorderingAllowed(false);
        int[] widths = {110, 42, 50, 50, 110, 75, 52, 120, 170};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable t, Object value, boolean selected,
                                                                      boolean focus, int row, int column) {
                super.getTableCellRendererComponent(t, value, selected, focus, row, column);
                OperatorClient.OperationView operation = model.rows.get(t.convertRowIndexToModel(row));
                if (!selected) {
                    setBackground(row % 2 == 0 ? Color.WHITE : new Color(245, 247, 250));
                    setForeground(column == 4 ? stateColor(operation.state()) : new Color(35, 45, 60));
                }
                setFont(t.getFont().deriveFont(column == 4 ? Font.BOLD : Font.PLAIN));
                setToolTipText(column == 0 ? operation.evento() : column == 8 ? operation.resolvingCellHuella()
                        : column == 7 ? operation.status() : String.valueOf(value));
                return this;
            }
        });
        logs.setEditable(false);
        logs.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        logs.setLineWrap(true);
        logs.setWrapStyleWord(true);
        JScrollPane logScroll = new JScrollPane(logs);
        logScroll.setBorder(BorderFactory.createTitledBorder("Bitácora de eventos y acuses"));
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, new JScrollPane(table), logScroll);
        split.setResizeWeight(0.72);
        split.setDividerLocation(245);
        split.setContinuousLayout(true);
        root.add(split, BorderLayout.CENTER);
        status.setFont(status.getFont().deriveFont(11f));
        root.add(status, BorderLayout.SOUTH);
        client.addListener(this);
        client.operations().forEach(model::update);
        poller = new javax.swing.Timer(300, event -> refreshStatus());
        poller.start();
        refreshStatus();
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent event) {
                poller.stop();
                client.removeListener(OperatorUi.this);
                client.close();
            }
        });
        setLocationByPlatform(true);
        WindowBounds.apply(this);
    }

    private JPanel controls() {
        JPanel panel = new JPanel(new BorderLayout(4, 6));
        JPanel heading = new JPanel(new BorderLayout());
        JLabel title = new JLabel("Foliado · " + client.name());
        title.setFont(title.getFont().deriveFont(Font.BOLD, 18f));
        heading.add(title, BorderLayout.WEST);
        JLabel note = new JLabel("Una cola por operación · resultado + mínimo de acuses");
        note.setFont(note.getFont().deriveFont(11f));
        heading.add(note, BorderLayout.EAST);
        panel.add(heading, BorderLayout.NORTH);
        JPanel inputs = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        JLabel aLabel = new JLabel("A:");
        aLabel.setLabelFor(operandA);
        inputs.add(aLabel);
        inputs.add(operandA);
        JLabel bLabel = new JLabel("B:");
        bLabel.setLabelFor(operandB);
        inputs.add(bLabel);
        inputs.add(operandB);
        for (AdsService service : AdsService.values()) {
            JButton button = new JButton(service.name());
            button.setToolTipText("Encolar " + service + " con los operandos A y B");
            button.addActionListener(event -> enqueue(service, 1));
            inputs.add(button);
        }
        JButton burst = new JButton("x5 SUM");
        burst.setToolTipText("Encolar cinco sumas: A+B, (A+1)+(B+1), …");
        burst.addActionListener(event -> enqueue(AdsService.SUM, 5));
        inputs.add(burst);
        panel.add(inputs, BorderLayout.CENTER);
        JPanel minimums = new JPanel(new FlowLayout(FlowLayout.LEFT, 7, 0));
        minimums.add(new JLabel("Mínimo de acuses:"));
        for (AdsService service : AdsService.values()) {
            JSpinner spinner = new JSpinner(new SpinnerNumberModel(client.minimum(service), 1, Integer.MAX_VALUE, 1));
            spinner.setPreferredSize(new Dimension(65, 26));
            JLabel label = new JLabel(service.name());
            label.setLabelFor(spinner);
            minimums.add(label);
            minimums.add(spinner);
            spinner.addChangeListener(event -> client.setMinimum(service, ((Number) spinner.getValue()).intValue()));
        }
        panel.add(minimums, BorderLayout.SOUTH);
        return panel;
    }

    private void enqueue(AdsService service, int count) {
        try {
            double a = Double.parseDouble(operandA.getText().trim());
            double b = Double.parseDouble(operandB.getText().trim());
            for (int i = 0; i < count; i++) client.enqueue(service, a + i, b + i);
        } catch (IllegalArgumentException error) {
            JOptionPane.showMessageDialog(this, "Escribe operandos numéricos finitos (usa punto decimal).",
                    "Operandos inválidos", JOptionPane.WARNING_MESSAGE);
        }
    }

    private void refreshStatus() {
        status.setText((client.isConnected() ? "Conectado a " : "Sin enlace con ") + client.nodeLabel()
                + "    |    Ajenos ignorados " + client.foreignMessages()
                + "    |    Duplicados ignorados " + client.duplicateMessages());
    }

    private static Color stateColor(OperatorClient.State state) {
        return switch (state) {
            case EN_COLA -> new Color(82, 91, 104);
            case ENVIADA -> new Color(20, 82, 160);
            case REINTENTO -> new Color(145, 83, 0);
            case COMPLETADA -> new Color(16, 112, 67);
            case FALLIDA -> new Color(177, 36, 47);
        };
    }

    @Override public void onUpdate(OperatorClient.OperationView operation) {
        SwingUtilities.invokeLater(() -> model.update(operation));
    }

    @Override public void onLog(String text) {
        SwingUtilities.invokeLater(() -> {
            logs.append(TIME.format(LocalTime.now()) + "  " + text + "\n");
            if (logs.getDocument().getLength() > 100_000) {
                try { logs.getDocument().remove(0, 20_000); }
                catch (javax.swing.text.BadLocationException ignored) { /* Límite no crítico de la vista. */ }
            }
            logs.setCaretPosition(logs.getDocument().getLength());
        });
    }

    private static final class OperationsModel extends AbstractTableModel {
        private final String[] columns = {"Evento", "Op", "A", "B", "Estado", "Acuses", "Intento", "Resultado", "Célula"};
        final List<OperatorClient.OperationView> rows = new ArrayList<>();
        private final Map<String, Integer> indexes = new HashMap<>();

        void update(OperatorClient.OperationView operation) {
            Integer row = indexes.get(operation.evento());
            if (row == null) {
                int index = rows.size();
                indexes.put(operation.evento(), index);
                rows.add(operation);
                fireTableRowsInserted(index, index);
            } else {
                // Una notificación ya encolada nunca revierte una vista más reciente.
                if (rows.get(row).updatedAt() > operation.updatedAt()) return;
                rows.set(row, operation);
                fireTableRowsUpdated(row, row);
            }
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return columns.length; }
        @Override public String getColumnName(int column) { return columns[column]; }
        @Override public Object getValueAt(int row, int column) {
            OperatorClient.OperationView operation = rows.get(row);
            return switch (column) {
                case 0 -> Huella.corta(operation.evento());
                case 1 -> operation.service().name();
                case 2 -> operation.a();
                case 3 -> operation.b();
                case 4 -> operation.state().name();
                case 5 -> operation.acks() + "/" + operation.min();
                case 6 -> operation.intento();
                case 7 -> operation.result() == null ? ObjectsText.status(operation.status()) : operation.result();
                case 8 -> operation.resolvingCellName() == null ? "—"
                        : operation.resolvingCellName() + " · " + Huella.corta(operation.resolvingCellHuella());
                default -> "";
            };
        }
    }

    private static final class ObjectsText {
        static String status(String status) { return status == null ? "—" : status; }
    }
}
