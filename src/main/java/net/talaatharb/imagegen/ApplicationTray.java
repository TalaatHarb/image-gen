package net.talaatharb.imagegen;

import java.awt.AWTException;
import java.awt.Color;
import java.awt.CheckboxMenuItem;
import java.awt.EventQueue;
import java.awt.Graphics2D;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.lang.reflect.InvocationTargetException;

import javafx.application.Platform;
import javafx.stage.Stage;
import net.talaatharb.imagegen.ui.MainController;

/** Bridges native AWT tray events to the JavaFX application thread. */
final class ApplicationTray implements AutoCloseable {
    private final Stage stage;
    private final MainController controller;
    private TrayIcon icon;
    private CheckboxMenuItem mcp;
    private MenuItem mcpSettings;
    private CheckboxMenuItem gpu;
    private MenuItem gpuSettings;

    ApplicationTray(Stage stage, MainController controller) {
        this.stage = stage;
        this.controller = controller;
    }

    void install() throws AWTException {
        if (!SystemTray.isSupported()) {
            throw new AWTException("The system tray is not supported on this desktop.");
        }
        AWTException[] failure = new AWTException[1];
        boolean mcpEnabled = controller.mcpEnabledProperty().get();
        boolean gpuEnabled = controller.gpuEnabledProperty().get();
        boolean gpuDisabled = controller.gpuToggleDisabledProperty().get();
        boolean gpuSettingsDisabled = controller.gpuSettingsDisabledProperty().get();
        onAwtThread(() -> {
            PopupMenu menu = new PopupMenu();
            MenuItem maximize = new MenuItem("Maximize");
            maximize.addActionListener(e -> Platform.runLater(this::maximize));
            MenuItem exit = new MenuItem("Exit");
            exit.addActionListener(e -> Platform.runLater(Platform::exit));
            menu.add(maximize);
            menu.addSeparator();
            mcp = new CheckboxMenuItem("MCP server", mcpEnabled);
            mcp.addItemListener(e -> {
                boolean enabled = mcp.getState();
                Platform.runLater(() -> {
                    controller.setMcpEnabled(enabled);
                    updateMcpMenu(controller.mcpEnabledProperty().get());
                });
            });
            mcpSettings = new MenuItem("MCP settings...");
            mcpSettings.setEnabled(!mcp.getState());
            mcpSettings.addActionListener(e -> Platform.runLater(() -> {
                maximize();
                controller.showMcpSettings();
            }));
            menu.add(mcp);
            menu.add(mcpSettings);
            menu.addSeparator();
            gpu = new CheckboxMenuItem("GPU acceleration", gpuEnabled);
            gpu.setEnabled(!gpuDisabled);
            gpu.addItemListener(e -> {
                boolean enabled = gpu.getState();
                Platform.runLater(() -> {
                    controller.setGpuEnabled(enabled);
                    updateGpuMenu();
                });
            });
            gpuSettings = new MenuItem("GPU settings...");
            gpuSettings.setEnabled(!gpuSettingsDisabled);
            gpuSettings.addActionListener(e -> Platform.runLater(() -> {
                if (!controller.gpuSettingsDisabledProperty().get()) {
                    maximize();
                    controller.showGpuSettings();
                }
            }));
            menu.add(gpu);
            menu.add(gpuSettings);
            menu.addSeparator();
            menu.add(exit);
            TrayIcon candidate = new TrayIcon(createIcon(), "Image Gen Studio", menu);
            candidate.setImageAutoSize(true);
            candidate.addActionListener(e -> Platform.runLater(this::maximize));
            try {
                SystemTray.getSystemTray().add(candidate);
                icon = candidate;
            } catch (AWTException e) {
                failure[0] = e;
            }
        });
        if (failure[0] != null) {
            throw failure[0];
        }
        controller.mcpEnabledProperty().addListener((observable, oldValue, enabled) -> updateMcpMenu(enabled));
        controller.gpuEnabledProperty().addListener((observable, oldValue, enabled) -> updateGpuMenu());
        controller.gpuToggleDisabledProperty().addListener((observable, oldValue, disabled) -> updateGpuMenu());
        controller.gpuSettingsDisabledProperty().addListener((observable, oldValue, disabled) -> updateGpuMenu());
        Platform.setImplicitExit(false);
        stage.setOnCloseRequest(event -> {
            event.consume();
            stage.hide();
        });
    }

    private void updateMcpMenu(boolean enabled) {
        EventQueue.invokeLater(() -> {
            mcp.setState(enabled);
            mcpSettings.setEnabled(!enabled);
        });
    }

    private void updateGpuMenu() {
        boolean enabled = controller.gpuEnabledProperty().get();
        boolean toggleDisabled = controller.gpuToggleDisabledProperty().get();
        boolean settingsDisabled = controller.gpuSettingsDisabledProperty().get();
        EventQueue.invokeLater(() -> {
            gpu.setState(enabled);
            gpu.setEnabled(!toggleDisabled);
            gpuSettings.setEnabled(!settingsDisabled);
        });
    }

    void maximize() {
        stage.setIconified(false);
        stage.setMaximized(true);
        stage.show();
        stage.toFront();
        stage.requestFocus();
    }

    private static BufferedImage createIcon() {
        BufferedImage image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setColor(new Color(37, 99, 235));
            graphics.fillRoundRect(0, 0, 32, 32, 8, 8);
            graphics.setColor(Color.WHITE);
            // A "picture" glyph: sun over two mountains.
            graphics.fillOval(19, 6, 7, 7);
            graphics.fillPolygon(new int[] {3, 13, 23}, new int[] {27, 12, 27}, 3);
            graphics.fillPolygon(new int[] {14, 22, 30}, new int[] {27, 17, 27}, 3);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    private static void onAwtThread(Runnable action) {
        if (EventQueue.isDispatchThread()) {
            action.run();
            return;
        }
        try {
            EventQueue.invokeAndWait(action);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while updating the application tray", e);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("Could not update the application tray", e.getCause());
        }
    }

    @Override
    public void close() {
        onAwtThread(() -> {
            if (icon != null) {
                SystemTray.getSystemTray().remove(icon);
                icon = null;
            }
        });
        stage.setOnCloseRequest(null);
    }
}
