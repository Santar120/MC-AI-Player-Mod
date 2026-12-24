package com.example.aiplayer.client;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.client.event.AddGuiOverlayLayersEvent;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.client.gui.overlay.ForgeLayer;

/** Two-column spectator HUD for passive NPC context, local grids, and explored lattice cells. */
@OnlyIn(Dist.CLIENT)
public final class NpcSpectatorOverlay {
    private static final int MAX_EVENTS = 32;
    private static final Deque<TraceEvent> EVENTS = new ArrayDeque<>();
    private static boolean registered;
    private static boolean active;
    private static Boolean previousPauseOnLostFocus;
    private static UUID npcId;
    private static String npcName = "";
    private static String state = "";
    private static String mission = "";
    private static String currentTask = "";
    private static String observation = "";
    private static String controlMode = "";
    private static String perception = "";
    private static int rightPage;

    private record TraceEvent(String type, String details, long time) {}

    private NpcSpectatorOverlay() {}

    public static void init() {
        if (registered) {
            return;
        }
        registered = true;
        AddGuiOverlayLayersEvent.BUS.addListener(event -> event.getLayeredDraw().add(
            Identifier.withDefaultNamespace("aiplayer_spectator_trace"), new TraceLayer()));
        InputEvent.Key.BUS.addListener(event -> onKey(event.getKey(), event.getAction()));
        InputEvent.MouseButton.Pre.BUS.addListener(event -> {
            final Minecraft minecraft = Minecraft.getInstance();
            if (!active || minecraft.player == null || minecraft.gui.screen() != null) {
                return false;
            }
            releaseCursor(minecraft);
            return true;
        });
        net.minecraftforge.event.TickEvent.ClientTickEvent.Post.BUS.addListener(event -> {
            final Minecraft minecraft = Minecraft.getInstance();
            if (active && minecraft.player != null && minecraft.gui.screen() == null) {
                releaseCursor(minecraft);
            }
        });
        net.minecraftforge.client.event.ClientPlayerNetworkEvent.LoggingOut.BUS.addListener(event -> clear());
    }

    public static void onTrace(final UUID entityId, final String name, final String type,
                               final String details, final boolean isActive) {
        if ("STOP".equals(type) || !isActive) {
            clear();
            return;
        }
        if ("START".equals(type)) {
            final Minecraft minecraft = Minecraft.getInstance();
            if (!active && minecraft.options != null) {
                previousPauseOnLostFocus = minecraft.options.pauseOnLostFocus;
            }
            active = true;
            npcId = entityId;
            npcName = name;
            state = "";
            mission = "";
            currentTask = "";
            observation = "";
            controlMode = "";
            perception = "";
            rightPage = 0;
            EVENTS.clear();
            if (minecraft.options != null) {
                minecraft.options.pauseOnLostFocus = false;
            }
            if (minecraft.player != null && minecraft.gui.screen() == null) {
                releaseCursor(minecraft);
            }
            return;
        }
        if (!active || !entityId.equals(npcId)) {
            return;
        }
        npcName = name;
        if ("STATE".equals(type)) {
            state = details;
        } else if ("MISSION".equals(type)) {
            mission = details;
        } else if ("TURN INPUT".equals(type)) {
            currentTask = details;
        } else if ("OBSERVATION".equals(type)) {
            observation = details;
        } else if ("PERCEPTION".equals(type)) {
            perception = details;
        } else if ("CONTROL MODE".equals(type)) {
            controlMode = details;
        } else if ("TOOL RESULT: perceive".equals(type)) {
            observation = details;
        } else if ("TOOL CALL: perceive".equals(type)) {
            return;
        } else {
            addEvent(type, details);
        }
    }

    private static void releaseCursor(final Minecraft minecraft) {
        if (minecraft.mouseHandler.isMouseGrabbed()) {
            minecraft.mouseHandler.releaseMouse();
        }
    }

    private static void addEvent(final String type, final String details) {
        EVENTS.addLast(new TraceEvent(type, details, System.currentTimeMillis()));
        while (EVENTS.size() > MAX_EVENTS) {
            EVENTS.removeFirst();
        }
    }

    private static void clear() {
        if (previousPauseOnLostFocus != null) {
            Minecraft.getInstance().options.pauseOnLostFocus = previousPauseOnLostFocus;
            previousPauseOnLostFocus = null;
        }
        active = false;
        npcId = null;
        npcName = "";
        state = "";
        mission = "";
        currentTask = "";
        observation = "";
        controlMode = "";
        perception = "";
        rightPage = 0;
        EVENTS.clear();
    }

    private static void onKey(final int key, final int action) {
        final Minecraft minecraft = Minecraft.getInstance();
        if (!active || action != InputConstants.PRESS || minecraft.player == null || minecraft.gui.screen() != null) {
            return;
        }
        if (key == InputConstants.KEY_RIGHT || key == InputConstants.KEY_DOWN) {
            rightPage = (rightPage + 1) % RIGHT_PAGE_COUNT;
        } else if (key == InputConstants.KEY_LEFT || key == InputConstants.KEY_UP) {
            rightPage = (rightPage + 1) % RIGHT_PAGE_COUNT;
        }
    }

    /** Number of right-panel pages: status, surroundings, inventory, grids, lattice. */
    private static final int RIGHT_PAGE_COUNT = 6;

    private static final class TraceLayer implements ForgeLayer {
        @Override
        public void extract(final GuiGraphicsExtractor graphics, final DeltaTracker deltaTracker) {
            final Minecraft minecraft = Minecraft.getInstance();
            if (!active || minecraft.player == null || minecraft.level == null || minecraft.gui.screen() != null) {
                return;
            }

            final int gap = 10;
            final int width = Math.min(390, Math.max(180, (graphics.guiWidth() - 3 * gap) / 2));
            final int height = Math.min(440, graphics.guiHeight() - 20);
            if (height < 80) {
                return;
            }
            final int leftX = gap;
            final int rightX = graphics.guiWidth() - gap - width;
            final int top = gap;
            final int bottom = top + height;
            graphics.fill(leftX, top, leftX + width, bottom, 0xE00B1018);
            graphics.fill(rightX, top, rightX + width, bottom, 0xE00B1018);
            graphics.fill(leftX, top, leftX + width, top + 2, 0xFF53A6E8);
            graphics.fill(rightX, top, rightX + width, top + 2, 0xFFE0A84B);

            final Font font = minecraft.font;
            final int contentXLeft = leftX + 10;
            final int contentXRight = rightX + 10;
            final int contentWidth = width - 20;
            int y = top + 9;
            graphics.text(font, npcName + " | MISSION", contentXLeft, y, 0xFFFFFFFF);
            y += 17;
            y = drawSection(graphics, font, "LATEST TURN TASK", currentTask, contentXLeft, y,
                contentWidth, 3, bottom - 8);
            y += 5;
            y = drawDataSection(graphics, font, "GOALS & SUBGOALS", mission, contentXLeft, y,
                contentWidth, Math.max(5, (bottom - y - 100) / 9), bottom - 8);
            y += 5;
            y = drawDataSection(graphics, font, "STATUS", state, contentXLeft, y,
                contentWidth, 12, bottom - 8);
            y += 5;
            drawDataSection(graphics, font, "CONTROL MODE", controlMode, contentXLeft, y,
                contentWidth, 3, bottom - 8);

            y = top + 9;
            final Map<String, String> sections = parsePerceiveSections(observation);
            // Pages reflect the A/B/C architecture so you can see each tier's latest output and
            // confirm the system is actually moving along.
            final String rightTitle = switch (rightPage) {
                case 0 -> "A · CONSCIOUS  [1/" + RIGHT_PAGE_COUNT + "]";
                case 1 -> "B · RECONCILER  [2/" + RIGHT_PAGE_COUNT + "]";
                case 2 -> "C · CONSOLIDATOR  [3/" + RIGHT_PAGE_COUNT + "]";
                case 3 -> "SURROUNDINGS (B's view)  [4/" + RIGHT_PAGE_COUNT + "]";
                case 4 -> "PERCEPTION (what it sees)  [5/" + RIGHT_PAGE_COUNT + "]";
                default -> "STATUS & INVENTORY  [6/" + RIGHT_PAGE_COUNT + "]";
            };
            graphics.text(font, rightTitle, contentXRight, y, 0xFFFFFFFF);
            y += 17;
            switch (rightPage) {
                case 0 -> drawTierChat(graphics, font, "A — what the conscious agent said & did",
                    new String[] {"NPC RESPONSE", "TOOL CALL", "TOOL RESULT", "TURN INPUT"},
                    contentXRight, y, contentWidth, bottom - 8);
                case 1 -> drawTierChat(graphics, font, "B — what the reconciler flagged & changed",
                    new String[] {"B RECONCILE"},
                    contentXRight, y, contentWidth, bottom - 8);
                case 2 -> drawTierChat(graphics, font, "C — what the consolidator did",
                    new String[] {"C CONSOLIDATE"},
                    contentXRight, y, contentWidth, bottom - 8);
                case 3 -> {
                    // B's perceived data: the compact surroundings observation.
                    y = drawSection(graphics, font, "CURRENT SURROUNDINGS", observation,
                        contentXRight, y, contentWidth, Math.max(4, (bottom - y - 10) / 9), bottom - 8);
                    y += 6;
                    drawSection(graphics, font, "IN FRONT / ENTITIES",
                        sections.getOrDefault("inFront", "") + "\n" + sections.getOrDefault("entities", ""),
                        contentXRight, y, contentWidth, Math.max(3, (bottom - y - 10) / 9), bottom - 8);
                }
                case 4 -> {
                    // PERCEPTION: exactly what the NPC sees this turn (passive state + nearby view
                    // with directions), so you can verify its perception is wide enough to plan.
                    drawSection(graphics, font, "WHAT THE NPC SEES", perception,
                        contentXRight, y, contentWidth, Math.max(4, (bottom - y - 10) / 9), bottom - 8);
                }
                default -> {
                    y = drawSection(graphics, font, "NPC STATUS", sections.getOrDefault("status", ""),
                        contentXRight, y, contentWidth, Math.min(12, Math.max(5, (bottom - y - 100) / 9)),
                        bottom - 8);
                    y += 6;
                    graphics.fill(contentXRight, y, contentXRight + contentWidth, y + 1, 0xFF526274);
                    y += 6;
                    drawSection(graphics, font, "INVENTORY", sections.getOrDefault("inventory", ""),
                        contentXRight, y, contentWidth, Math.max(3, (bottom - y - 10) / 9), bottom - 8);
                }
            }
            graphics.fill(rightX + 1, bottom - 20, rightX + width - 1, bottom - 1, 0xE018202C);
            graphics.text(font, "CURSOR FREE  |  ARROWS: PAGE  |  /ai-player spectate stop",
                contentXRight, bottom - 14, 0xFFB7C7D8);
        }

        /**
         * Splits the raw perceive observation into named text sections so each can be shown on its
         * own page. Returns a map keyed by section name ("status", "inFront", "entities",
         * "inventory"). Grid and lattice sections are intentionally excluded — they have dedicated
         * pages with custom renderers.
         */
        private static Map<String, String> parsePerceiveSections(final String observation) {
            final Map<String, String> sections = new LinkedHashMap<>();
            if (observation == null || observation.isBlank()) {
                return sections;
            }
            final StringBuilder current = new StringBuilder();
            String section = null;
            String skipUntil = null;
            for (final String line : observation.split("\\R")) {
                // Grid and lattice blocks are rendered by dedicated pages; skip their lines but keep
                // parsing for the text sections that follow them.
                if (skipUntil != null) {
                    if (line.startsWith(skipUntil)) {
                        skipUntil = null;
                    }
                    continue;
                }
                final String gridEnd = gridOrLatticeEndMarker(line);
                if (gridEnd != null) {
                    skipUntil = gridEnd;
                    continue;
                }
                final String next = sectionForLine(line);
                if (next != null) {
                    if (section != null) {
                        sections.put(section, current.toString().trim());
                    }
                    section = next;
                    current.setLength(0);
                }
                if (section != null) {
                    if (!current.isEmpty()) {
                        current.append('\n');
                    }
                    current.append(line);
                }
            }
            if (section != null) {
                sections.put(section, current.toString().trim());
            }
            return sections;
        }

        /**
         * If this line starts a grid or lattice block, returns the marker that ends that block so
         * the parser can skip it; otherwise null.
         */
        private static String gridOrLatticeEndMarker(final String line) {
            if (line.startsWith("Nearby head-level grid")) {
                return "End head-level grid.";
            }
            if (line.startsWith("Nearby walk-surface grid")) {
                return "End walk-surface grid.";
            }
            if (line.startsWith("Remembered 3D lattice:")) {
                return "End remembered 3D lattice.";
            }
            return null;
        }

        /** Returns the section name this line starts, or null if it continues the current section. */
        private static String sectionForLine(final String line) {
            if (line.startsWith("You are at ")) {
                return "status";
            }
            if (line.startsWith("In front of you:")) {
                return "inFront";
            }
            if (line.startsWith("Nearby entities:")) {
                return "entities";
            }
            if (line.startsWith("Your inventory:")) {
                return "inventory";
            }
            return null;
        }

        private static int drawRecentActions(final GuiGraphicsExtractor graphics, final Font font,
                                             final int x, final int y, final int width, final int bottom) {
            graphics.text(font, "RECENT ACTIONS", x, y, 0xFF8FC8F2);
            int currentY = y + 13;
            final List<TraceEvent> events = new ArrayList<>(EVENTS);
            for (int i = events.size() - 1; i >= 0 && currentY < bottom - 25; i--) {
                final TraceEvent traceEvent = events.get(i);
                final String label = age(traceEvent.time()) + " | " + traceEvent.type();
                graphics.text(font, label, x, currentY, 0xFFFFD27A);
                currentY += 11;
                currentY = drawText(graphics, font, traceEvent.details(), x, currentY,
                    width, 3, bottom - 24, 0xFFE8E8E8);
                currentY += 4;
            }
            return currentY;
        }

        /**
         * Draws a tier's "chat" — the recent trace events whose type starts with one of the given
         * prefixes, newest first, as a scrolling log. Used for the A/B/C pages so you can see each
         * tier's latest output and confirm the system is moving.
         */
        private static int drawTierChat(final GuiGraphicsExtractor graphics, final Font font,
                                        final String subtitle, final String[] typePrefixes,
                                        final int x, final int y, final int width, final int bottom) {
            graphics.text(font, subtitle, x, y, 0xFF8FC8F2);
            int currentY = y + 15;
            // Iterate newest -> oldest so the MOST RECENT event is at the TOP (visible first),
            // scrolling down to older ones. (EVENTS is oldest-first, so walk it backwards.)
            final List<TraceEvent> events = new ArrayList<>(EVENTS);
            boolean any = false;
            for (int i = events.size() - 1; i >= 0; i--) {
                if (currentY >= bottom - 12) {
                    break;
                }
                final TraceEvent traceEvent = events.get(i);
                if (!matchesAnyPrefix(traceEvent.type(), typePrefixes)) {
                    continue;
                }
                any = true;
                final String label = age(traceEvent.time()) + " | " + traceEvent.type();
                graphics.text(font, label, x, currentY, 0xFFFFD27A);
                currentY += 11;
                currentY = drawText(graphics, font, traceEvent.details(), x, currentY,
                    width, 4, bottom - 10, 0xFFE8E8E8);
                currentY += 4;
            }
            if (!any) {
                graphics.text(font, "(no activity from this tier yet)", x, currentY, 0xFFB7C7D8);
            }
            return currentY;
        }

        /** True if the event type starts with any of the given prefixes. */
        private static boolean matchesAnyPrefix(final String type, final String[] prefixes) {
            for (final String prefix : prefixes) {
                if (type.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        private static int drawSection(final GuiGraphicsExtractor graphics, final Font font, final String title,
                                       final String content, final int x, final int y, final int width,
                                       final int maxLines, final int bottom) {
            graphics.text(font, title, x, y, 0xFF8FC8F2);
            return drawText(graphics, font, content, x, y + 12, width, maxLines, bottom, 0xFFE8E8E8);
        }

        private static int drawDataSection(final GuiGraphicsExtractor graphics, final Font font, final String title,
                                           final String content, final int x, final int y, final int width,
                                           final int maxLines, final int bottom) {
            graphics.text(font, title, x, y, 0xFF8FC8F2);
            if (content == null || content.isBlank()) {
                graphics.text(font, "(waiting for data)", x, y + 12, 0xFFE8E8E8);
                return y + 22;
            }

            int currentY = y + 12;
            int linesDrawn = 0;
            boolean truncated = false;
            for (final String paragraph : content.split("\\R")) {
                if (paragraph.isBlank()) {
                    currentY += 3;
                    continue;
                }
                if (isDataHeading(paragraph)) {
                    if (linesDrawn >= maxLines || currentY + 8 > bottom) {
                        truncated = true;
                        break;
                    }
                    graphics.text(font, paragraph, x, currentY, 0xFF74BCEB);
                    currentY += 10;
                    linesDrawn++;
                    continue;
                }
                for (final String line : wrap(font, paragraph, width)) {
                    if (linesDrawn >= maxLines || currentY + 8 > bottom) {
                        truncated = true;
                        break;
                    }
                    graphics.text(font, line, x, currentY, 0xFFE8E8E8);
                    currentY += 9;
                    linesDrawn++;
                }
                if (truncated) {
                    break;
                }
            }
            if (truncated && currentY + 8 <= bottom) {
                graphics.text(font, "...", x, currentY, 0xFFB7C7D8);
                currentY += 9;
            }
            return currentY;
        }

        private static boolean isDataHeading(final String line) {
            return switch (line) {
                case "LOCATION", "VITALS", "CONDITION", "ROLE", "LONG-TERM GOAL", "SHARED PROJECT",
                     "CURRENT PLAN", "SUBGOALS" -> true;
                default -> false;
            };
        }

        private static int drawText(final GuiGraphicsExtractor graphics, final Font font, final String content,
                                    final int x, final int startY, final int width, final int maxLines,
                                    final int bottom, final int color) {
            if (content == null || content.isBlank()) {
                graphics.text(font, "(waiting for data)", x, startY, color);
                return startY + 10;
            }
            final List<String> lines = wrap(font, content, width);
            int y = startY;
            int linesDrawn = 0;
            for (final String line : lines) {
                if (linesDrawn >= maxLines || y + 8 > bottom) {
                    break;
                }
                graphics.text(font, line, x, y, color);
                y += 9;
                linesDrawn++;
            }
            if (linesDrawn < lines.size() && linesDrawn > 0 && y + 8 <= bottom) {
                graphics.text(font, "...", x, y, color);
                y += 9;
            }
            return y;
        }

        private static List<String> wrap(final Font font, final String text, final int width) {
            final List<String> lines = new ArrayList<>();
            for (final String paragraph : text.split("\\R")) {
                final StringBuilder current = new StringBuilder();
                for (final String word : paragraph.split("\\s+")) {
                    if (word.isEmpty()) {
                        continue;
                    }
                    final String candidate = current.isEmpty() ? word : current + " " + word;
                    if (font.width(candidate) > width && !current.isEmpty()) {
                        lines.add(current.toString());
                        current.setLength(0);
                    }
                    if (font.width(word) > width) {
                        final StringBuilder fragment = new StringBuilder();
                        for (final char ch : word.toCharArray()) {
                            if (font.width(fragment.toString() + ch) > width && !fragment.isEmpty()) {
                                lines.add(fragment.toString());
                                fragment.setLength(0);
                            }
                            fragment.append(ch);
                        }
                        current.append(fragment);
                    } else if (current.isEmpty()) {
                        current.append(word);
                    } else {
                        current.append(' ').append(word);
                    }
                }
                if (!current.isEmpty()) {
                    lines.add(current.toString());
                }
            }
            return lines;
        }

        private static String age(final long time) {
            final long seconds = Math.max(0, (System.currentTimeMillis() - time) / 1000);
            return seconds == 0 ? "now" : seconds + "s ago";
        }
    }
}
