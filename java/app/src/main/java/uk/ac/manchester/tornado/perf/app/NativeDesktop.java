// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import uk.ac.manchester.tornado.perf.core.Command;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * File dialogs and opening files and links with the operating system's own programs, so the window needs no GUI
 * toolkit of its own: macOS {@code osascript} and {@code open}; Windows PowerShell (Windows Forms dialogs) and
 * {@code start}; Linux {@code zenity} or {@code kdialog}, else Swing's file chooser, and {@code xdg-open}.
 */
final class NativeDesktop implements Api.Desktop {
    static final String OS = System.getProperty("os.name").toLowerCase(Locale.ROOT);
    static final boolean MAC = OS.startsWith("mac"), WINDOWS = OS.startsWith("windows");

    @Override
    public synchronized String choosePath(String kind, String title) {
        String t = title == null || title.isEmpty() ? ("folder".equals(kind) ? "Choose a folder" : "Choose a file") : title;
        try {
            if (MAC) return run(macDialog(kind, t));
            if (WINDOWS) return run(windowsDialog(kind, t));
            if (Command.which("zenity").isPresent()) return run(zenity(kind, t));
            if (Command.which("kdialog").isPresent()) return run(kdialog(kind, t));
            return swing(kind, t);
        } catch (IOException e) {
            throw new IllegalStateException("No file dialog: " + e.getMessage(), e);
        }
    }

    @Override
    public void open(Path path) {
        if (!Files.exists(path)) throw new IllegalArgumentException(path + " does not exist.");
        openWithSystem(path.toAbsolutePath().toString());
    }

    /**
     * A problem in a system dialog, for when there is no window and no terminal. With {@code action} the dialog offers
     * it next to "Close" and returns whether it was chosen. Nothing happens where no dialog program exists.
     */
    static boolean problem(String title, String text, String action) {
        List<String> cmd;
        if (MAC) {
            String buttons = action == null ? "{\"Close\"}" : "{\"Close\", " + applescript(action) + "}";
            cmd = List.of("osascript", "-e", "button returned of (display dialog " + applescript(text) + " with title " + applescript(title)
                    + " buttons " + buttons + " default button " + (action == null ? "\"Close\"" : applescript(action)) + " with icon caution)");
        } else if (WINDOWS) {
            String t = text.replace("'", "''"), ti = title.replace("'", "''");
            cmd = List.of("powershell", "-NoProfile", "-STA", "-Command", "Add-Type -AssemblyName System.Windows.Forms; "
                    + "$r = [System.Windows.Forms.MessageBox]::Show('" + t + (action == null ? "" : "\n\n" + action.replace("'", "''") + "?")
                    + "', '" + ti + "', '" + (action == null ? "OK" : "YesNo") + "', 'Warning'); if ($r -eq 'Yes') { 'yes' }");
        } else if (Command.which("zenity").isPresent()) {
            String markup = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            cmd = action == null ? List.of("zenity", "--error", "--width=560", "--title=" + title, "--text=" + markup)
                    : List.of("zenity", "--question", "--width=560", "--title=" + title, "--text=" + markup, "--ok-label=" + action, "--cancel-label=Close");
        } else if (Command.which("kdialog").isPresent()) {
            cmd = action == null ? List.of("kdialog", "--title", title, "--error", text)
                    : List.of("kdialog", "--title", title, "--yes-label", action, "--no-label", "Close", "--warningyesno", text);
        } else {
            return false;  // no dialog program: the message went to stderr
        }
        try {
            Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            int code = p.waitFor();
            if (action == null) return false;
            if (MAC) return out.equals(action);
            if (WINDOWS) return out.equals("yes");
            return code == 0;  // zenity --question and kdialog --warningyesno: 0 is the action
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Opens a file, folder or web link with the system's default program. */
    static void openWithSystem(String target) {
        List<String> cmd = MAC ? List.of("open", target)
                : WINDOWS ? List.of("rundll32", "url.dll,FileProtocolHandler", target)
                : List.of("xdg-open", target);
        try {
            new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot open " + target + ": " + e.getMessage(), e);
        }
    }

    static List<String> macDialog(String kind, String title) {
        String prompt = applescript(title);
        String choose = switch (kind) {
            case "folder" -> "choose folder with prompt " + prompt;
            case "save" -> "choose file name with prompt " + prompt;
            default -> "choose file with prompt " + prompt;
        };
        return List.of("osascript", "-e", "POSIX path of (" + choose + ")");
    }

    static String applescript(String s) { return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }

    static List<String> windowsDialog(String kind, String title) {
        String t = title.replace("'", "''");
        String script = "Add-Type -AssemblyName System.Windows.Forms; " + switch (kind) {
            case "folder" -> "$d = New-Object System.Windows.Forms.FolderBrowserDialog; $d.Description = '" + t + "'; "
                    + "if ($d.ShowDialog() -eq 'OK') { $d.SelectedPath }";
            case "save" -> "$d = New-Object System.Windows.Forms.SaveFileDialog; $d.Title = '" + t + "'; "
                    + "if ($d.ShowDialog() -eq 'OK') { $d.FileName }";
            default -> "$d = New-Object System.Windows.Forms.OpenFileDialog; $d.Title = '" + t + "'; "
                    + "if ($d.ShowDialog() -eq 'OK') { $d.FileName }";
        };
        return List.of("powershell", "-NoProfile", "-STA", "-Command", script);
    }

    static List<String> zenity(String kind, String title) {
        List<String> cmd = new ArrayList<>(List.of("zenity", "--file-selection", "--title=" + title));
        if ("folder".equals(kind)) cmd.add("--directory");
        if ("save".equals(kind)) cmd.addAll(List.of("--save", "--confirm-overwrite"));
        return cmd;
    }

    static List<String> kdialog(String kind, String title) {
        String op = switch (kind) {
            case "folder" -> "--getexistingdirectory";
            case "save" -> "--getsavefilename";
            default -> "--getopenfilename";
        };
        return List.of("kdialog", "--title", title, op, System.getProperty("user.home"));
    }

    /** The chosen path, or "" when the dialog was cancelled. */
    static String run(List<String> cmd) throws IOException {
        Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        try {
            return p.waitFor() == 0 ? out : "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    /** Linux without zenity or kdialog: Swing's chooser (part of the JDK). */
    static String swing(String kind, String title) {
        javax.swing.JFileChooser c = new javax.swing.JFileChooser();
        c.setDialogTitle(title);
        if ("folder".equals(kind)) c.setFileSelectionMode(javax.swing.JFileChooser.DIRECTORIES_ONLY);
        int r = "save".equals(kind) ? c.showSaveDialog(null) : c.showOpenDialog(null);
        return r == javax.swing.JFileChooser.APPROVE_OPTION ? c.getSelectedFile().getAbsolutePath() : "";
    }
}
