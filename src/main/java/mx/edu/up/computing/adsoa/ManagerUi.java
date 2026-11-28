package mx.edu.up.computing.adsoa;

import com.formdev.flatlaf.FlatDarkLaf;
import mx.edu.up.computing.ads.AdsService;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextPane;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.border.EmptyBorder;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import javax.swing.text.BadLocationException;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;

/** Consola operativa: hereda la paleta y controles FlatDarkLaf del parcial 2. */
public final class ManagerUi extends JFrame implements ManagerClient.Listener {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final Color RED = new Color(255, 125, 115);
    private static final Color GREEN = new Color(117, 214, 158);
    private final ManagerClient client;
    private final DefaultTableModel model = new DefaultTableModel(
            new String[]{"Nodo / células", "Huella", "Servicios", "Estado", "Carpeta / pares"}, 0) {
        @Override public boolean isCellEditable(int row, int column) { return false; }
    };
    private final JTable table = new JTable(model);
    private final JTextPane feed = new JTextPane();
    private final JLabel counts = new JLabel("Consulte la topología para descubrir las células.");
    private final JLabel status = new JLabel("Sin enlace");
    private final JComboBox<AdsService> service = new JComboBox<>(AdsService.values());
    private final JComboBox<String> version = new JComboBox<>(new String[]{"v1", "v2"});
    private final List<JButton> actions = new ArrayList<>();
    private final List<ManagerClient.CellInfo> rowCells = new ArrayList<>();
    private final JButton ping = new JButton("Consultar topología (PING)");
    private final javax.swing.Timer timer;
    private boolean busy;

    public ManagerUi(ManagerClient client) {
        this.client = client;
        FlatDarkLaf.setup();
        setTitle("Gestor de microservicios (célula " + Huella.corta(client.huella()) + ")");
        setSize(1000, 620);
        setMinimumSize(new Dimension(850, 540));
        setLocationRelativeTo(null);
        WindowBounds.apply(this);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        build();
        client.addListener(this);
        onTopology(client.topology());
        for (ManagerClient.Event event : client.events()) onEvent(event);
        timer = new javax.swing.Timer(1000, e -> {
            status.setText(client.isConnected() ? "Enlace activo · GESTOR " + Huella.corta(client.huella()) : "Sin enlace · reconectando");
            status.setForeground(client.isConnected() ? GREEN : RED);
        });
        timer.start();
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent e) {
                timer.stop();
                client.removeListener(ManagerUi.this);
                client.close();
            }
        });
    }

    private void build() {
        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBorder(new EmptyBorder(12, 14, 12, 14));
        setContentPane(root);
        JPanel header = new JPanel(new BorderLayout(10, 8));
        JLabel title = new JLabel("Campo de datos · gestión y monitor");
        title.setFont(new Font("SansSerif", Font.BOLD, 17));
        header.add(title, BorderLayout.WEST);
        header.add(ping, BorderLayout.EAST);
        header.add(counts, BorderLayout.SOUTH);
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(60, 60, 60)), new EmptyBorder(0, 0, 10, 0)));
        root.add(header, BorderLayout.NORTH);
        ping.addActionListener(e -> consult());

        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        table.setRowHeight(28);
        table.setFillsViewportHeight(true);
        table.getTableHeader().setReorderingAllowed(false);
        table.getColumnModel().getColumn(0).setPreferredWidth(130);
        table.getColumnModel().getColumn(1).setPreferredWidth(105);
        table.getColumnModel().getColumn(2).setPreferredWidth(330);
        table.getColumnModel().getColumn(3).setPreferredWidth(60);
        table.getColumnModel().getColumn(4).setPreferredWidth(200);
        table.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable source, Object value, boolean selected,
                                                                       boolean focused, int row, int column) {
                Component component = super.getTableCellRendererComponent(source, value, selected, focused, row, column);
                ManagerClient.CellInfo cell = row < rowCells.size() ? rowCells.get(row) : null;
                component.setFont(source.getFont().deriveFont(cell == null ? Font.BOLD : Font.PLAIN));
                if (!selected) component.setForeground(cell != null && !cell.alive() ? RED : source.getForeground());
                if (component instanceof javax.swing.JComponent swing) swing.setToolTipText(value == null ? null : value.toString());
                return component;
            }
        });
        table.getSelectionModel().addListSelectionListener(e -> updateActions());
        JPanel topology = new JPanel(new BorderLayout(8, 8));
        topology.add(new JScrollPane(table), BorderLayout.CENTER);
        JPanel tools = new JPanel(new java.awt.GridLayout(2, 1, 0, 7));
        JPanel installation = new JPanel(new FlowLayout(FlowLayout.LEFT, 7, 0));
        installation.add(new JLabel("Células: selección múltiple · servicio:"));
        installation.add(service);
        addAction(installation, "Alta (200)", "install");
        addAction(installation, "Baja (201)", "remove");
        JPanel changes = new JPanel(new FlowLayout(FlowLayout.LEFT, 7, 0));
        addAction(changes, "Desactivar (202)", "disable");
        addAction(changes, "Reactivar (203)", "enable");
        changes.add(new JLabel("Versión:"));
        changes.add(version);
        addAction(changes, "Sustituir versión", "replace");
        tools.add(installation);
        tools.add(changes);
        topology.add(tools, BorderLayout.SOUTH);

        JPanel monitor = new JPanel(new BorderLayout(5, 5));
        monitor.add(new JLabel("Eventos · resultados por célula, alertas y reclamos de clonación"), BorderLayout.NORTH);
        feed.setEditable(false);
        feed.setFont(new Font("Monospaced", Font.PLAIN, 12));
        monitor.add(new JScrollPane(feed), BorderLayout.CENTER);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, topology, monitor);
        split.setResizeWeight(0.64);
        split.setDividerLocation(300);
        split.setContinuousLayout(true);
        root.add(split, BorderLayout.CENTER);
        root.add(status, BorderLayout.SOUTH);
        updateActions();
    }

    private void addAction(JPanel parent, String label, String command) {
        JButton button = new JButton(label);
        button.addActionListener(e -> apply(command));
        actions.add(button);
        parent.add(button);
    }

    public void consult() {
        work(() -> client.ping().summary());
    }

    private List<String> selectedTargets() {
        List<String> targets = new ArrayList<>();
        for (int row : table.getSelectedRows()) {
            if (row < rowCells.size()) {
                ManagerClient.CellInfo cell = rowCells.get(row);
                if (cell != null && cell.alive()) targets.add(cell.huella());
            }
        }
        return targets;
    }

    private void apply(String command) {
        List<String> targets = selectedTargets();
        if (targets.isEmpty()) return;
        String selectedService = ((AdsService) service.getSelectedItem()).name();
        String selectedVersion = (String) version.getSelectedItem();
        work(() -> {
            String event = switch (command) {
                case "install" -> client.install(selectedService, targets);
                case "replace" -> client.replace(selectedService, targets, selectedVersion);
                case "remove" -> client.remove(selectedService, targets);
                case "disable" -> client.disable(selectedService, targets);
                case "enable" -> client.enable(selectedService, targets);
                default -> throw new IllegalArgumentException("Orden desconocida: " + command);
            };
            return "Orden enviada a " + targets.size() + " células; evento=" + event + ". Espere SVC_RESULT por célula.";
        });
    }

    private void work(Callable<String> operation) {
        if (busy) return;
        busy = true;
        ping.setEnabled(false);
        status.setText("Procesando…");
        updateActions();
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() throws Exception { return operation.call(); }
            @Override protected void done() {
                busy = false;
                ping.setEnabled(true);
                updateActions();
                try { append("GESTOR " + get(), false); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                catch (ExecutionException e) {
                    String message = e.getCause().getMessage();
                    append("ERROR " + message, true);
                    JOptionPane.showMessageDialog(ManagerUi.this, message, "Orden no completada", JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    private void updateActions() {
        boolean enabled = !busy && !selectedTargets().isEmpty();
        for (JButton button : actions) button.setEnabled(enabled);
    }

    @Override public void onTopology(ManagerClient.Topology topology) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> onTopology(topology));
            return;
        }
        Set<String> selected = new HashSet<>(selectedTargets());
        table.clearSelection();
        model.setRowCount(0);
        rowCells.clear();
        Set<String> serviceHuellas = new HashSet<>();
        for (ManagerClient.CellInfo cell : topology.cells()) serviceHuellas.add(cell.huella());
        for (ManagerClient.NodeInfo node : topology.nodes()) {
            rowCells.add(null);
            model.addRow(new Object[]{"Nodo " + node.id() + " :" + node.port(), "", "", "", String.join(", ", node.pares())});
            for (ManagerClient.CellInfo cell : topology.cells()) {
                if (!node.id().equals(cell.nodeId())) continue;
                String services = String.join(", ", cell.servicios().entrySet().stream()
                        .sorted(java.util.Map.Entry.comparingByKey()).map(entry -> entry.getKey()
                                + (cell.versiones().containsKey(entry.getKey()) ? " v" + cell.versiones().get(entry.getKey()) : "")
                                + ":" + entry.getValue()).toList());
                rowCells.add(cell);
                model.addRow(new Object[]{"    " + cell.name(), Huella.corta(cell.huella()),
                        services.isEmpty() ? "Sin servicios" : services, cell.alive() ? "VIVA" : "CAÍDA", cell.home()});
                if (selected.contains(cell.huella()) && cell.alive()) table.addRowSelectionInterval(rowCells.size() - 1, rowCells.size() - 1);
            }
            // PONG_NODE incluye también las GUI y el gestor, que no emiten PONG_CELL.
            // Su estado es el del último PONG del nodo, no un latido de servicios.
            Set<String> registeredHuellas = new HashSet<>();
            for (String registered : node.cells()) {
                String[] parts = registered.split("\\|", 3);
                if (parts.length != 3 || serviceHuellas.contains(parts[0]) || !registeredHuellas.add(parts[0])) continue;
                rowCells.add(null); // Una GUI no puede ser destinataria de órdenes de servicio.
                model.addRow(new Object[]{"    " + parts[1] + " [" + parts[2] + "]", Huella.corta(parts[0]),
                        "—", "CONECTADA (último PONG)", ""});
            }
        }
        counts.setText(String.join("    ·    ", java.util.Arrays.stream(AdsService.values())
                .map(svc -> svc.name() + " vivas: " + topology.liveCounts().getOrDefault(svc.name(), 0)
                        + "/" + AdsoaConstants.DEFAULT_MIN).toList()));
        updateActions();
    }

    @Override public void onEvent(ManagerClient.Event event) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> onEvent(event));
            return;
        }
        appendAt(event.timestamp(), event.type() + " · " + event.cell() + " · "
                + (event.service() == null ? "" : event.service() + " · ")
                + (event.status() == null ? "" : event.status() + " · ") + event.text()
                + " [evento=" + event.evento() + "]", "ALERT".equals(event.type()) || "ERROR".equals(event.status()));
    }

    private void append(String text, boolean error) { appendAt(System.currentTimeMillis(), text, error); }

    private void appendAt(long timestamp, String text, boolean error) {
        SimpleAttributeSet style = new SimpleAttributeSet();
        StyleConstants.setForeground(style, error ? RED : feed.getForeground());
        try {
            var doc = feed.getStyledDocument();
            doc.insertString(doc.getLength(), "[" + TIME.format(Instant.ofEpochMilli(timestamp)) + "] " + text + "\n", style);
            if (doc.getLength() > 150_000) doc.remove(0, doc.getLength() - 120_000);
            feed.setCaretPosition(doc.getLength());
        } catch (BadLocationException e) {
            throw new IllegalStateException("No se pudo mostrar la bitácora", e);
        }
    }
}
