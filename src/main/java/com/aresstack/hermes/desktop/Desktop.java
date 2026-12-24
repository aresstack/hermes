package com.aresstack.hermes.desktop;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.GDI32;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HBITMAP;
import com.sun.jna.platform.win32.WinDef.HDC;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.RECT;
import com.sun.jna.platform.win32.WinGDI;
import com.sun.jna.platform.win32.WinGDI.BITMAPINFO;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The user's Windows desktop as an outside observer sees it: the open top-level windows and pictures of them. Nothing
 * has to be built into the programs shown. Pictures are taken with {@code PrintWindow}, so a window covered by others
 * is still shown as it is; only where a program does not answer that call the visible screen area is copied instead.
 */
public final class Desktop {
    private static final int PW_RENDERFULLCONTENT = 2;
    private static final int DWMWA_EXTENDED_FRAME_BOUNDS = 9;
    private static final int DWMWA_CLOAKED = 14;
    private static final int GWL_EXSTYLE = -20;
    private static final int WS_EX_TOOLWINDOW = 0x80;
    private static final int SRCCOPY = 0x00CC0020;
    private static final int PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;

    /** @param id stable for the lifetime of the window; accepted by {@link #capture} */
    public record Window(String id, String title, String program, int width, int height, boolean minimized) {
    }

    public record Picture(byte[] png, int width, int height, String note) {
    }

    interface User32Extra extends StdCallLibrary {
        User32Extra INSTANCE = Native.load("user32", User32Extra.class, W32APIOptions.DEFAULT_OPTIONS);

        boolean IsIconic(HWND window);

        boolean PrintWindow(HWND window, HDC target, int flags);
    }

    interface Dwm extends StdCallLibrary {
        Dwm INSTANCE = Native.load("dwmapi", Dwm.class);

        int DwmGetWindowAttribute(HWND window, int attribute, Pointer value, int size);
    }

    private record Found(HWND handle, Window window) {
    }

    /** The windows a user would find on the taskbar, topmost first. */
    public List<Window> windows() {
        List<Window> windows = new ArrayList<>();
        for (Found found : find()) windows.add(found.window());
        return windows;
    }

    /**
     * @param window   id from {@link #windows()} or part of a title; blank for the whole desktop
     * @param maxWidth wider pictures are scaled down to this width
     */
    public Picture capture(String window, int maxWidth) throws IOException {
        if (window == null || window.isBlank()) {
            User32 user = User32.INSTANCE;
            int x = user.GetSystemMetrics(76), y = user.GetSystemMetrics(77);
            int width = user.GetSystemMetrics(78), height = user.GetSystemMetrics(79);
            return picture(copyScreen(x, y, width, height), maxWidth, "Ganzer Bildschirm");
        }
        Found found = match(find(), window);
        if (found == null) {
            throw new IllegalArgumentException("Kein Fenster passt zu „" + window + "“. Offene Fenster: "
                    + titles(windows()));
        }
        if (found.window().minimized()) {
            throw new IllegalStateException("Das Fenster „" + found.window().title()
                    + "“ ist minimiert; ein minimiertes Fenster zeichnet nichts.");
        }
        return captureWindow(found, maxWidth);
    }

    static Found match(List<Found> all, String wanted) {
        String needle = wanted.strip().toLowerCase(Locale.ROOT);
        for (Found found : all) if (found.window().id().equals(needle)) return found;
        for (Found found : all) if (found.window().title().toLowerCase(Locale.ROOT).equals(needle)) return found;
        for (Found found : all) if (found.window().title().toLowerCase(Locale.ROOT).contains(needle)) return found;
        for (Found found : all) if (found.window().program().toLowerCase(Locale.ROOT).contains(needle)) return found;
        return null;
    }

    private static String titles(List<Window> windows) {
        StringBuilder text = new StringBuilder();
        for (Window window : windows) text.append(text.length() == 0 ? "" : "; ").append(window.title());
        return text.toString();
    }

    private List<Found> find() {
        List<Found> found = new ArrayList<>();
        User32 user = User32.INSTANCE;
        user.EnumWindows((handle, data) -> {
            if (!user.IsWindowVisible(handle)) return true;
            if ((user.GetWindowLong(handle, GWL_EXSTYLE) & WS_EX_TOOLWINDOW) != 0) return true;
            char[] buffer = new char[512];
            int length = user.GetWindowText(handle, buffer, buffer.length);
            if (length <= 0) return true;
            try (Memory cloaked = new Memory(4)) {
                cloaked.setInt(0, 0);
                if (Dwm.INSTANCE.DwmGetWindowAttribute(handle, DWMWA_CLOAKED, cloaked, 4) == 0
                        && cloaked.getInt(0) != 0) {
                    return true; // background store apps and windows on other virtual desktops
                }
            }
            RECT bounds = frame(handle);
            found.add(new Found(handle, new Window(
                    Long.toHexString(Pointer.nativeValue(handle.getPointer())),
                    new String(buffer, 0, length), program(handle),
                    bounds.right - bounds.left, bounds.bottom - bounds.top,
                    User32Extra.INSTANCE.IsIconic(handle))));
            return true;
        }, null);
        return found;
    }

    private static String program(HWND handle) {
        IntByReference process = new IntByReference();
        User32.INSTANCE.GetWindowThreadProcessId(handle, process);
        HANDLE opened = Kernel32.INSTANCE.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, process.getValue());
        if (opened == null) return "";
        try {
            char[] path = new char[1024];
            IntByReference size = new IntByReference(path.length);
            if (!Kernel32.INSTANCE.QueryFullProcessImageName(opened, 0, path, size)) return "";
            String full = new String(path, 0, size.getValue());
            return full.substring(full.lastIndexOf('\\') + 1);
        } finally {
            Kernel32.INSTANCE.CloseHandle(opened);
        }
    }

    /** The window as drawn, without the invisible resize border Windows adds around it. */
    private static RECT frame(HWND handle) {
        RECT frame = new RECT();
        if (Dwm.INSTANCE.DwmGetWindowAttribute(handle, DWMWA_EXTENDED_FRAME_BOUNDS, frame.getPointer(),
                frame.size()) == 0) {
            frame.read();
            if (frame.right > frame.left && frame.bottom > frame.top) return frame;
        }
        RECT outer = new RECT();
        User32.INSTANCE.GetWindowRect(handle, outer);
        return outer;
    }

    private Picture captureWindow(Found found, int maxWidth) throws IOException {
        HWND handle = found.handle();
        RECT outer = new RECT();
        User32.INSTANCE.GetWindowRect(handle, outer);
        RECT frame = frame(handle);
        int width = outer.right - outer.left, height = outer.bottom - outer.top;
        if (width <= 0 || height <= 0) throw new IllegalStateException("Das Fenster hat keine Fläche.");
        BufferedImage image = printWindow(handle, width, height);
        String note = "Fenster „" + found.window().title() + "“";
        if (image == null || blank(image)) {
            image = copyScreen(outer.left, outer.top, width, height);
            note += " (als Bildschirmausschnitt: das Programm zeichnet sich nicht auf Anfrage; verdeckende Fenster"
                    + " sind mit im Bild)";
        }
        int left = Math.max(0, frame.left - outer.left), top = Math.max(0, frame.top - outer.top);
        int right = Math.min(width, frame.right - outer.left), bottom = Math.min(height, frame.bottom - outer.top);
        if (right > left && bottom > top && (left > 0 || top > 0 || right < width || bottom < height)) {
            image = image.getSubimage(left, top, right - left, bottom - top);
        }
        return picture(image, maxWidth, note);
    }

    private static BufferedImage printWindow(HWND handle, int width, int height) {
        User32 user = User32.INSTANCE;
        GDI32 gdi = GDI32.INSTANCE;
        HDC windowDc = user.GetDC(handle);
        if (windowDc == null) return null;
        HDC memory = gdi.CreateCompatibleDC(windowDc);
        HBITMAP bitmap = gdi.CreateCompatibleBitmap(windowDc, width, height);
        try {
            HANDLE previous = gdi.SelectObject(memory, bitmap);
            boolean painted = User32Extra.INSTANCE.PrintWindow(handle, memory, PW_RENDERFULLCONTENT);
            gdi.SelectObject(memory, previous);
            return painted ? pixels(memory, bitmap, width, height) : null;
        } finally {
            gdi.DeleteObject(bitmap);
            gdi.DeleteDC(memory);
            user.ReleaseDC(handle, windowDc);
        }
    }

    private static BufferedImage copyScreen(int x, int y, int width, int height) {
        User32 user = User32.INSTANCE;
        GDI32 gdi = GDI32.INSTANCE;
        HDC screen = user.GetDC(null);
        HDC memory = gdi.CreateCompatibleDC(screen);
        HBITMAP bitmap = gdi.CreateCompatibleBitmap(screen, width, height);
        try {
            HANDLE previous = gdi.SelectObject(memory, bitmap);
            gdi.BitBlt(memory, 0, 0, width, height, screen, x, y, SRCCOPY);
            gdi.SelectObject(memory, previous);
            return pixels(memory, bitmap, width, height);
        } finally {
            gdi.DeleteObject(bitmap);
            gdi.DeleteDC(memory);
            user.ReleaseDC(null, screen);
        }
    }

    private static BufferedImage pixels(HDC context, HBITMAP bitmap, int width, int height) {
        BITMAPINFO info = new BITMAPINFO();
        info.bmiHeader.biWidth = width;
        info.bmiHeader.biHeight = -height; // top-down
        info.bmiHeader.biPlanes = 1;
        info.bmiHeader.biBitCount = 32;
        info.bmiHeader.biCompression = WinGDI.BI_RGB;
        try (Memory buffer = new Memory((long) width * height * 4)) {
            GDI32.INSTANCE.GetDIBits(context, bitmap, 0, height, buffer, info, WinGDI.DIB_RGB_COLORS);
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            image.setRGB(0, 0, width, height, buffer.getIntArray(0, width * height), 0, width);
            return image;
        }
    }

    /** A program that ignores {@code PrintWindow} leaves the bitmap in one colour. */
    static boolean blank(BufferedImage image) {
        int first = image.getRGB(0, 0) & 0xFFFFFF;
        int stepX = Math.max(1, image.getWidth() / 64), stepY = Math.max(1, image.getHeight() / 64);
        for (int y = 0; y < image.getHeight(); y += stepY) {
            for (int x = 0; x < image.getWidth(); x += stepX) {
                if ((image.getRGB(x, y) & 0xFFFFFF) != first) return false;
            }
        }
        return true;
    }

    static Picture picture(BufferedImage image, int maxWidth, String note) throws IOException {
        BufferedImage result = scaled(image, maxWidth);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(result, "png", png);
        String size = image.getWidth() + "×" + image.getHeight() + " px"
                + (result == image ? "" : ", Bild " + result.getWidth() + "×" + result.getHeight() + " px");
        return new Picture(png.toByteArray(), result.getWidth(), result.getHeight(), note + ", " + size);
    }

    static BufferedImage scaled(BufferedImage image, int maxWidth) {
        if (maxWidth <= 0 || image.getWidth() <= maxWidth) return image;
        int height = Math.max(1, Math.round(image.getHeight() * (maxWidth / (float) image.getWidth())));
        BufferedImage target = new BufferedImage(maxWidth, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        // Halve repeatedly first: one bicubic step over a large factor drops thin lines and small text.
        BufferedImage source = image;
        while (source.getWidth() / 2 >= maxWidth) {
            BufferedImage half = new BufferedImage(source.getWidth() / 2, Math.max(1, source.getHeight() / 2),
                    BufferedImage.TYPE_INT_RGB);
            Graphics2D step = half.createGraphics();
            step.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            step.drawImage(source, 0, 0, half.getWidth(), half.getHeight(), null);
            step.dispose();
            source = half;
        }
        graphics.drawImage(source, 0, 0, maxWidth, height, null);
        graphics.dispose();
        return target;
    }
}
