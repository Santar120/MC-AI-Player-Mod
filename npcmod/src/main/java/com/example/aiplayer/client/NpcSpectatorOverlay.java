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
    private static final int RIGHT_PAGE_COUNT = 5;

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
            final String rightTitle = switch (rightPage) {
                case 0 -> "STATUS & ACTIONS  [1/" + RIGHT_PAGE_COUNT + "]";
                case 1 -> "SURROUNDINGS  [2/" + RIGHT_PAGE_COUNT + "]";
                case 2 -> "INVENTORY  [3/" + RIGHT_PAGE_COUNT + "]";
                case 3 -> "LOCAL GRIDS  [4/" + RIGHT_PAGE_COUNT + "]";
                default -> "EXPLORED 3D LATTICE  [5/" + RIGHT_PAGE_COUNT + "]";
            };
            graphics.text(font, rightTitle, contentXRight, y, 0xFFFFFFFF);
            y += 17;
            switch (rightPage) {
                case 0 -> {
                    y = drawSection(graphics, font, "NPC STATUS", sections.getOrDefault("status", ""),
                        contentXRight, y, contentWidth, Math.min(16, Math.max(5, (bottom - y - 145) / 9)),
                        bottom - 8);
                    y += 6;
                    graphics.fill(contentXRight, y, contentXRight + contentWidth, y + 1, 0xFF526274);
                    y += 6;
                    y = drawRecentActions(graphics, font, contentXRight, y, contentWidth, bottom);
                }
                case 1 -> {
                    y = drawSection(graphics, font, "IN FRONT OF YOU", sections.getOrDefault("inFront", ""),
                        contentXRight, y, contentWidth, Math.min(12, Math.max(4, (bottom - y - 60) / 9)),
                        bottom - 8);
                    y += 6;
                    drawSection(graphics, font, "NEARBY ENTITIES", sections.getOrDefault("entities", ""),
                        contentXRight, y, contentWidth, Math.max(3, (bottom - y - 10) / 9), bottom - 8);
                }
                case 2 -> drawSection(graphics, font, "INVENTORY", sections.getOrDefault("inventory", ""),
                    contentXRight, y, contentWidth, Math.max(4, (bottom - y - 10) / 9), bottom - 8);
                case 3 -> drawGridPage(graphics, font, observation, contentXRight, y, contentWidth, bottom - 28);
                default -> drawLatticePage(graphics, font, observation, contentXRight, y, contentWidth, bottom - 28);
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

        private static void drawGridPage(final GuiGraphicsExtractor graphics, final Font font,
                                        final String observation, final int x, final int y,
                                        final int width, final int bottom) {
            final List<String[]> headRows = parseGridRows(observation, "Nearby head-level grid",
                "End head-level grid.", "Head-level legend:");
            final List<String[]> feetRows = parseGridRows(observation, "Nearby walk-surface grid",
                "End walk-surface grid.", "Grid legend:");
            final List<String> paletteEntries = parsePaletteEntries(observation);
            String unmappedSummary = "";
            if (observation != null) {
                for (final String line : observation.split("\\R")) {
                    if (line.startsWith("Unmapped nearby materials")) {
                        unmappedSummary = line;
                        break;
                    }
                }
            }

            graphics.text(font, "NORTH (Z-) AT TOP  |  CENTERED ON NPC", x, y, 0xFFB7C7D8);
            int cursor = y + 14;

            final boolean hasHead = isValidGrid(headRows);
            final boolean hasFeet = isValidGrid(feetRows);
            if (!hasHead && !hasFeet) {
                graphics.text(font, "No grid data available yet.", x, cursor + 8, 0xFFE8E8E8);
                return;
            }

            // Square cells sized to fit both grids (plus labels/legend) in the available height.
            final int gridSize = Math.max(headRows.size(), feetRows.size());
            final int radius = gridSize / 2;
            final int labelWidth = font.width("z-" + radius) + 8;
            final int maxCellByWidth = (width - labelWidth) / Math.max(1, gridSize);
            // Per grid: title (9) + x-label row (10) + gridSize rows. Two grids + a gap + legend.
            final int fixedHeight = 9 + 10 + 6 + 9 + 10 + 18; // titles, label rows, gap, legend
            final int cell = Math.max(10,
                Math.min(maxCellByWidth, (bottom - cursor - fixedHeight) / (2 * gridSize)));

            if (hasHead) {
                cursor = drawSingleGrid(graphics, font, headRows, x, cursor, width, cell,
                    "HEAD LEVEL (face height)", 0xFF7FD4A8);
            }
            if (hasFeet) {
                cursor = drawSingleGrid(graphics, font, feetRows, x, cursor + 4, width, cell,
                    "FEET LEVEL (walk surface)", 0xFF8FC8F2);
            }

            cursor += 4;
            final List<String> legendLines = List.of(
                "Head: . clear | letter solid | ~ water | ! lava",
                "Feet: a material | #a obstacle | ~ water | ? unknown",
                "Height relative; >1 needs a route."
            );
            for (final String line : legendLines) {
                if (cursor + 8 > bottom) {
                    return;
                }
                graphics.text(font, line, x, cursor, 0xFFB7C7D8);
                cursor += 9;
            }
            drawPalette(graphics, font, paletteEntries, unmappedSummary, x, cursor, width, bottom);
        }

        /** Parses the z-rows of a named grid section from the observation text. */
        private static List<String[]> parseGridRows(final String observation, final String headerPrefix,
                                                    final String endMarker, final String legendPrefix) {
            final List<String[]> rows = new ArrayList<>();
            if (observation == null) {
                return rows;
            }
            boolean inGrid = false;
            for (final String line : observation.split("\\R")) {
                if (line.startsWith(headerPrefix)) {
                    inGrid = true;
                    continue;
                }
                if (inGrid && (line.startsWith(endMarker) || line.startsWith(legendPrefix))) {
                    break;
                }
                if (inGrid && line.startsWith("z")) {
                    final String[] cells = line.trim().split("\\s+");
                    if (cells.length > 1) {
                        rows.add(cells);
                    }
                }
            }
            return rows;
        }

        private static List<String> parsePaletteEntries(final String observation) {
            final List<String> paletteEntries = new ArrayList<>();
            if (observation == null) {
                return paletteEntries;
            }
            boolean inGrid = false;
            for (final String line : observation.split("\\R")) {
                if (line.startsWith("Nearby walk-surface grid")) {
                    inGrid = true;
                    continue;
                }
                if (inGrid && line.startsWith("End walk-surface grid.")) {
                    inGrid = false;
                    continue;
                }
                if (inGrid && line.startsWith("Palette ")) {
                    paletteEntries.add(compactPaletteEntry(line.substring("Palette ".length())));
                }
            }
            return paletteEntries;
        }

        private static boolean isValidGrid(final List<String[]> rows) {
            final int gridSize = rows.size();
            return gridSize >= 3 && gridSize % 2 == 1
                && rows.stream().allMatch(row -> row.length == gridSize + 1);
        }

        /** Draws one square-celled grid with a title and x/z labels; returns the y after the grid. */
        private static int drawSingleGrid(final GuiGraphicsExtractor graphics, final Font font,
                                          final List<String[]> rows, final int x, final int y,
                                          final int width, final int cell, final String title,
                                          final int labelColor) {
            final int gridSize = rows.size();
            final int radius = gridSize / 2;
            final int labelWidth = font.width("z-" + radius) + 8;
            final int tableWidth = labelWidth + cell * gridSize;
            final int gridX = x + Math.max(0, (width - tableWidth) / 2);

            graphics.text(font, title, x, y, labelColor);
            int gridY = y + 9;
            for (int col = -radius; col <= radius; col++) {
                final String label = "x" + (col > 0 ? "+" : "") + col;
                drawCenteredScaled(graphics, font, label, gridX + labelWidth + (col + radius) * cell,
                    gridY, cell, 10, 0.8f, 0xFF8FC8F2);
            }
            gridY += 10;

            for (int row = 0; row < gridSize; row++) {
                graphics.text(font, rows.get(row)[0], gridX, gridY + (cell - 9) / 2, 0xFF8FC8F2);
                for (int col = 0; col < gridSize; col++) {
                    final String value = rows.get(row)[col + 1];
                    final int cellX = gridX + labelWidth + col * cell;
                    graphics.fill(cellX, gridY, cellX + cell - 1, gridY + cell - 1, gridColor(value));
                    drawCenteredScaled(graphics, font, value, cellX, gridY, cell - 1, cell - 1,
                        0.8f, 0xFFFFFFFF);
                }
                gridY += cell;
            }
            return gridY;
        }

        private static void drawPalette(final GuiGraphicsExtractor graphics, final Font font,
                                        final List<String> paletteEntries, final String unmappedSummary,
                                        final int x, final int y, final int width, final int bottom) {
            final int entriesPerColumn = (paletteEntries.size() + 1) / 2;
            final int columnGap = 8;
            final int columnWidth = (width - columnGap) / 2;
            int gridY = y;
            boolean truncated = false;
            for (int row = 0; row < entriesPerColumn; row++) {
                if (gridY + 8 > bottom) {
                    truncated = true;
                    break;
                }
                for (int column = 0; column < 2; column++) {
                    final int index = row + column * entriesPerColumn;
                    if (index >= paletteEntries.size()) {
                        continue;
                    }
                    final String entry = paletteEntries.get(index);
                    final int entryX = x + column * (columnWidth + columnGap);
                    if (entry.length() > 4 && entry.charAt(1) == ' ' && entry.charAt(2) == '=') {
                        graphics.fill(entryX, gridY + 1, entryX + 8, gridY + 8,
                            dynamicGridColor(entry.charAt(0)));
                    }
                    graphics.text(font, trimToWidth(font, entry, columnWidth - 12),
                        entryX + 12, gridY, 0xFFE8E8E8);
                }
                gridY += 9;
            }
            if (truncated && gridY + 8 <= bottom) {
                graphics.text(font, "... more palette entries in observation", x, gridY, 0xFFB7C7D8);
            } else if (!unmappedSummary.isEmpty() && gridY + 8 <= bottom) {
                graphics.text(font, trimToWidth(font, unmappedSummary, width), x, gridY, 0xFFB7C7D8);
            }
        }

        private static void drawLatticePage(final GuiGraphicsExtractor graphics, final Font font,
                                            final String observation, final int x, final int y,
                                            final int width, final int bottom) {
            graphics.text(font, "EXPLORED TERRAIN (cached observations; not live visibility)",
                x, y, 0xFFB7C7D8);
            int currentY = y + 14;
            if (observation == null || observation.isBlank()) {
                graphics.text(font, "No lattice data available yet.", x, currentY, 0xFFE8E8E8);
                return;
            }
            boolean inLattice = false;
            boolean inGrid = false;
            String summary = "";
            final List<String[]> rows = new ArrayList<>();
            final List<String> pointLines = new ArrayList<>();
            for (final String line : observation.split("\\R")) {
                if (line.startsWith("Remembered 3D lattice:")) {
                    inLattice = true;
                    summary = line;
                    continue;
                }
                if (inLattice && line.startsWith("End remembered 3D lattice.")) {
                    break;
                }
                if (inLattice && line.startsWith("Remembered lattice grid")) {
                    inGrid = true;
                    continue;
                }
                if (inGrid && line.startsWith("End remembered lattice grid.")) {
                    inGrid = false;
                    continue;
                }
                if (inGrid && line.startsWith("z")) {
                    final String[] cells = line.trim().split("\\s+");
                    if (cells.length > 1) {
                        rows.add(cells);
                    }
                    continue;
                }
                if (inLattice && line.startsWith("Lattice cell:")) {
                    pointLines.add(line.substring("Lattice cell:".length()).trim());
                }
            }
            if (!inLattice) {
                graphics.text(font, "No nearby observed cells to display.", x, currentY, 0xFFE8E8E8);
                return;
            }
            graphics.text(font, trimToWidth(font, summary, width), x, currentY, 0xFF8FC8F2);
            currentY += 12;
            final int gridSize = rows.size();
            if (gridSize == 0 || gridSize % 2 == 0
                    || rows.stream().anyMatch(row -> row.length != gridSize + 1)) {
                graphics.text(font, "No remembered grid cells available.", x, currentY, 0xFFE8E8E8);
                return;
            }

            final int radius = gridSize / 2;
            final int labelWidth = font.width("z-" + radius) + 6;
            final int cellWidth = Math.max(15, Math.min(24, (width - labelWidth) / gridSize));
            final int cellHeight = 12;
            final int tableWidth = labelWidth + cellWidth * gridSize;
            final int gridX = x + Math.max(0, (width - tableWidth) / 2);
            for (int col = 0; col < gridSize; col++) {
                drawCentered(graphics, font, "x" + (col - radius > 0 ? "+" : "") + (col - radius),
                    gridX + labelWidth + col * cellWidth, currentY, cellWidth, 9, 0xFF8FC8F2);
            }
            currentY += 10;
            for (int row = 0; row < gridSize; row++) {
                graphics.text(font, rows.get(row)[0], gridX, currentY + 6, 0xFF8FC8F2);
                for (int col = 0; col < gridSize; col++) {
                    final String cell = rows.get(row)[col + 1];
                    final int cellX = gridX + labelWidth + col * cellWidth;
                    final int cellY = currentY + 1;
                    graphics.fill(cellX, cellY, cellX + cellWidth - 1, cellY + cellHeight - 1,
                        gridColor(cell));
                    drawCentered(graphics, font, cell, cellX, cellY + 6, cellWidth - 1,
                        cellHeight - 1, 0xFFFFFFFF);
                }
                currentY += cellHeight;
            }
            currentY += 4;
            graphics.text(font, "s = surface | # obstacle | ~ water | ! lava | ? unobserved",
                x, currentY, 0xFFB7C7D8);
            currentY += 12;
            graphics.text(font, "Nearby exact 3D observations:", x, currentY, 0xFF8FC8F2);
            currentY += 11;
            int shown = 0;
            for (final String point : pointLines) {
                if (shown >= 5 || currentY + 10 > bottom) {
                    break;
                }
                currentY = drawText(graphics, font, point, x, currentY, width, 2, bottom, 0xFFE8E8E8);
                currentY += 2;
                shown++;
            }
            if (shown == 0) {
                graphics.text(font, "No nearby exact coordinates.", x, currentY, 0xFFE8E8E8);
            }
        }

        private static int gridColor(final String cell) {
            if (cell.isEmpty()) {
                return 0xFF202A35;
            }
            return switch (cell.charAt(0)) {
                case '@' -> 0xFF28577A;
                case 'G' -> 0xFF315335;
                case 'D' -> 0xFF5C4630;
                case 'S' -> 0xFF51545A;
                case 'R' -> 0xFF766441;
                case 'T' -> 0xFF584437;
                case '~' -> 0xFF1A4B61;
                case 's' -> 0xFF315335;
                case '!' -> 0xFF713A2B;
                case '#' -> 0xFF633231;
                case '?' -> 0xFF27313B;
                case '*' -> 0xFF3A4852;
                default -> Character.isLetterOrDigit(cell.charAt(0))
                    ? dynamicGridColor(cell.charAt(0)) : 0xFF3A4852;
            };
        }

        private static String compactPaletteEntry(final String entry) {
            final int detailsStart = entry.indexOf(" [");
            final int tagsStart = entry.indexOf("; tags=", detailsStart);
            final int detailsEnd = entry.lastIndexOf(']');
            if (detailsStart < 0 || tagsStart < 0 || detailsEnd <= tagsStart) {
                return entry;
            }
            final String blockName = entry.substring(0, detailsStart);
            final String tags = entry.substring(tagsStart + "; tags=".length(), detailsEnd)
                .replace("base_stone_overworld", "stone")
                .replace("mineable_with_axe", "axe")
                .replace("mineable_with_pickaxe", "pickaxe")
                .replace("mineable_with_shovel", "shovel")
                .replace("mineable_with_hoe", "hoe");
            if (tags.equals("none of the tracked terrain/tool tags")) {
                return blockName;
            }
            return blockName + " [" + tags + "]";
        }

        private static String trimToWidth(final Font font, final String text, final int width) {
            if (font.width(text) <= width) {
                return text;
            }
            final String suffix = "...";
            int end = text.length();
            while (end > 0 && font.width(text.substring(0, end) + suffix) > width) {
                end--;
            }
            return text.substring(0, end) + suffix;
        }

        private static int dynamicGridColor(final char symbol) {
            final int[] colors = {
                0xFF3E6B5A, 0xFF66543C, 0xFF4A5E7A, 0xFF6A4D74,
                0xFF3C6C70, 0xFF76513F, 0xFF5C6540, 0xFF6A4E54,
                0xFF4B5F55, 0xFF675F42, 0xFF4D5874, 0xFF705A3D
            };
            return colors[Math.floorMod(symbol, colors.length)];
        }

        private static void drawCentered(final GuiGraphicsExtractor graphics, final Font font,
                                         final String text, final int x, final int y,
                                         final int width, final int height, final int color) {
            graphics.text(font, text, x + Math.max(0, (width - font.width(text)) / 2),
                y + Math.max(0, (height - 9) / 2), color);
        }

        /**
         * Draws text centered in a box, scaled by {@code scale}, using the current pose matrix so
         * small cells can hold multi-character labels. The pose is restored after drawing.
         */
        private static void drawCenteredScaled(final GuiGraphicsExtractor graphics, final Font font,
                                               final String text, final int x, final int y,
                                               final int width, final int height,
                                               final float scale, final int color) {
            final float textWidth = font.width(text) * scale;
            final float textHeight = 9f * scale;
            final float drawX = x + Math.max(0, (width - textWidth) / 2f);
            final float drawY = y + Math.max(0, (height - textHeight) / 2f);
            graphics.pose().pushMatrix();
            graphics.pose().translate(drawX, drawY);
            graphics.pose().scale(scale, scale);
            graphics.text(font, text, 0, 0, color);
            graphics.pose().popMatrix();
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
