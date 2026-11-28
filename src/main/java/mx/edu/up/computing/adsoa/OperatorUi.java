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
    private final JTextArea details = new JTextArea("Selecciona un folio para ver sus acuses y resultado.");
    private final JTable table = new JTable(model);
    private final JLabel status = new JLabel();
    private final javax.swing.Timer poller;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    public OperatorUi(OperatorClient client) {
        this.client = client;
        FlatLightLaf.setup();
        setTitle("GUI " + client.name() + " — Foliado (huella " + Huella.corta(client.huella()) + ")");
        setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        setSize(756, 400);
        setMinimumSize(new Dimension(756, 400));
        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setBorder(new EmptyBorder(10, 12, 10, 12));
        setContentPane(root);
        root.add(controls(), BorderLayout.NORTH);

        table.setRowHeight(22);
        table.setFont(table.getFont().deriveFont(11f));
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFillsViewportHeight(true);
        table.getTableHeader().setReorderingAllowed(false);
        int[] widths = {76, 50, 35, 38, 38, 90, 68, 47, 70, 34, 76};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable t, Object value, boolean selected,
                                                                      boolean focus, int row, int column) {
                super.getTableCellRendererComponent(t, value, selected, focus, row, column);
                OperatorClient.OperationView operation = model.rows.get(t.convertRowIndexToModel(row));
                if (!selected) {
                    setBackground(row % 2 == 0 ? Color.WHITE : new Color(245, 247, 250));
                    setForeground(column == 5 ? stateColor(operation.state()) : new Color(35, 45, 60));
                }
                setFont(t.getFont().deriveFont(column == 5 ? Font.BOLD : Font.PLAIN));
                setToolTipText(column == 0 ? operation.evento() : column == 10 ? operation.resolvingCellHuella()
                        : column == 6 ? "ACK de " + operation.ackSenders() + "; FALTARON " + operation.missingAckSenders()
                        : column == 8 ? operation.status() : String.valueOf(value));
                return this;
            }
        });
        table.getSelectionModel().addListSelectionListener(event -> {
            if (!event.getValueIsAdjusting()) showSelectedDetails();
        });
        details.setEditable(false);
        details.setLineWrap(true);
        details.setWrapStyleWord(true);
        details.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        details.setMargin(new Insets(4, 6, 4, 6));
        JTabbedPane evidence = new JTabbedPane();
        evidence.addTab("Detalle del folio", new JScrollPane(details));
        logs.setEditable(false);
        logs.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        logs.setLineWrap(true);
        logs.setWrapStyleWord(true);
        JScrollPane logScroll = new JScrollPane(logs);
        logScroll.setBorder(BorderFactory.createTitledBorder("Bitácora de eventos y acuses"));
        evidence.addTab("Bitácora", logScroll);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, new JScrollPane(table), evidence);
        split.setResizeWeight(0.55);
        split.setDividerLocation(108);
        split.setContinuousLayout(true);
        root.add(split, BorderLayout.CENTER);
        status.setFont(status.getFont().deriveFont(11f));
        status.setToolTipText("Ajenos: ACK y resultados destinados a otra huella GUI; se ignoran y nunca crean folios aquí. "
                + "Ausencias: pares folio/célula sin ACK observados al completar o vencer un plazo; no prueba de caída.");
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
        minimums.add(new JLabel("Min. # de ACK:"));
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
                + " | Ajenos " + client.foreignMessages()
                + " | Duplicados " + client.duplicateMessages()
                + " | ausencias detectadas " + client.detectedAbsences());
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
        SwingUtilities.invokeLater(() -> {
            Integer previousRow = model.indexes.get(operation.evento());
            boolean wasFinished = previousRow != null && model.rows.get(previousRow).completedAt() != 0;
            model.update(operation);
            if (!wasFinished && (operation.state() == OperatorClient.State.COMPLETADA || operation.state() == OperatorClient.State.FALLIDA)) {
                int row = model.indexes.get(operation.evento());
                table.setRowSelectionInterval(row, row);
            }
            showSelectedDetails();
        });
    }

    private void showSelectedDetails() {
        int row = table.getSelectedRow();
        if (row < 0) return;
        OperatorClient.OperationView op = model.rows.get(table.convertRowIndexToModel(row));
        details.setText("Folio: " + op.evento() + "\nHuella GUI: " + client.huella()
                + "\nCódigo solicitud: " + op.requestCode() + " · respuesta: " + ObjectsText.status(op.resultCode())
                + " · Estado: " + op.state() + " · ACK " + op.acks() + "/" + op.min()
                + "\nACK de: " + op.ackSenders()
                + "\nFALTARON: " + (op.state() == OperatorClient.State.COMPLETADA && !op.absencesFinalized()
                ? "(esperando 1.5 s)" : op.missingDescriptions().isEmpty() ? "ninguno detectado" : op.missingDescriptions())
                + "\nResultado: " + (op.result() == null ? ObjectsText.status(op.status()) : op.result())
                + " · versión: " + ObjectsText.status(op.version()) + " · célula: " + ObjectsText.status(op.resolvingCellName())
                + "\nIntentos: " + (op.sentAt() == 0 ? 0 : op.intento() + 1) + " (reintentos: " + op.intento() + ")");
        details.setCaretPosition(0);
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
        private final String[] columns = {"Folio", "Código", "Op", "A", "B", "Estado", "ACK x/min", "Intento", "Resultado", "v", "Célula"};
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
                case 1 -> operation.requestCode() + (operation.resultCode() == null ? "" : "/" + operation.resultCode());
                case 2 -> operation.service().name();
                case 3 -> operation.a();
                case 4 -> operation.b();
                case 5 -> operation.state().name();
                case 6 -> operation.acks() + "/" + operation.min();
                case 7 -> operation.intento();
                case 8 -> operation.result() == null ? ObjectsText.status(operation.status()) : operation.result();
                case 9 -> ObjectsText.status(operation.version());
                case 10 -> ObjectsText.status(operation.resolvingCellName());
                default -> "";
            };
        }
    }

    private static final class ObjectsText {
        static String status(String status) { return status == null ? "—" : status; }
    }
}
