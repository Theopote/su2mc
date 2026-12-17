package com.su2mc.client;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.Click;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

/**
 * In-HUD confirm dialog. Avoids {@code setScreen(ConfirmScreen)} which fights the
 * FormaCraft-style sidebar (currentScreen==null + GLFW cursor mode) and can leave
 * clicks dead after dismiss — especially with Director/Axiom input overlays.
 */
final class PanelConfirm {
    private final String title;
    private final String body;
    private final String yesLabel;
    private final String noLabel;
    private final Runnable onYes;
    private final Runnable onNo;
    private int yesX, yesY, yesW, yesH;
    private int noX, noY, noW, noH;

    PanelConfirm(String title, String body, String yesLabel, String noLabel, Runnable onYes, Runnable onNo) {
        this.title = title;
        this.body = body;
        this.yesLabel = yesLabel;
        this.noLabel = noLabel;
        this.onYes = onYes;
        this.onNo = onNo;
    }

    boolean mouseClicked(Click event) {
        if (event.button() != 0) return true;
        double x = event.x(), y = event.y();
        if (hit(x, y, yesX, yesY, yesW, yesH)) {
            if (onYes != null) onYes.run();
            return true;
        }
        if (hit(x, y, noX, noY, noW, noH)) {
            if (onNo != null) onNo.run();
            return true;
        }
        return true; // consume clicks while confirm is open
    }

    void render(DrawContext g, int panelWidth, int height) {
        var tr = MinecraftClient.getInstance().textRenderer;
        int pad = 10;
        int boxW = Math.max(160, panelWidth - 16);
        int boxX = 8;
        int boxY = Math.max(40, height / 2 - 70);
        int boxH = 140;
        g.fill(0, 0, panelWidth, height, 0xCC0A1018);
        g.fill(boxX, boxY, boxX + boxW, boxY + boxH, 0xF0182230);
        g.fill(boxX, boxY, boxX + boxW, boxY + 1, 0xFF2E856E);
        g.fill(boxX, boxY + boxH - 1, boxX + boxW, boxY + boxH, 0xFF2E856E);

        int ty = boxY + pad;
        g.drawText(tr, tr.trimToWidth(title, boxW - pad * 2), boxX + pad, ty, 0xFFFFFFFF, false);
        ty += 16;
        for (String line : wrap(tr, body, boxW - pad * 2)) {
            g.drawText(tr, line, boxX + pad, ty, 0xFFB5BFCD, false);
            ty += 12;
            if (ty > boxY + boxH - 40) break;
        }

        int btnW = Math.max(56, (boxW - pad * 2 - 8) / 2);
        int btnH = 20;
        int btnY = boxY + boxH - pad - btnH;
        yesX = boxX + pad;
        yesY = btnY;
        yesW = btnW;
        yesH = btnH;
        noX = boxX + boxW - pad - btnW;
        noY = btnY;
        noW = btnW;
        noH = btnH;

        g.fill(yesX, yesY, yesX + yesW, yesY + yesH, 0xFF8B3A3A);
        g.drawCenteredTextWithShadow(tr, Text.literal(yesLabel), yesX + yesW / 2, yesY + 6, 0xFFFFFFFF);
        g.fill(noX, noY, noX + noW, noY + noH, 0xFF2E856E);
        g.drawCenteredTextWithShadow(tr, Text.literal(noLabel), noX + noW / 2, noY + 6, 0xFFFFFFFF);
    }

    private static boolean hit(double x, double y, int bx, int by, int bw, int bh) {
        return x >= bx && x < bx + bw && y >= by && y < by + bh;
    }

    private static java.util.List<String> wrap(net.minecraft.client.font.TextRenderer tr, String text, int maxW) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String remaining = text == null ? "" : text;
        while (!remaining.isEmpty() && out.size() < 6) {
            String part = tr.trimToWidth(remaining, Math.max(1, maxW));
            if (part.isEmpty()) break;
            out.add(part);
            remaining = remaining.substring(part.length());
        }
        return out;
    }
}
