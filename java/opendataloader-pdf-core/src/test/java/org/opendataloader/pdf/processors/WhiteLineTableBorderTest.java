/*
 * Copyright 2025-2026 Hancom Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.opendataloader.pdf.processors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.opendataloader.pdf.api.Config;
import org.opendataloader.pdf.testsupport.TestSamples;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A table whose cells carry a white background must keep its black border grid.
 *
 * <p>Many report generators paint white bars behind text rows before they stroke the black
 * grid lines. veraPDF keeps both as line chunks in the page artifacts: a thin white filled
 * rectangle is reported as a horizontal line whose stroke colour is white. {@code
 * LinesCollection} collects every line chunk regardless of colour, so the white bars take
 * part in the border search. Their thickness inflates the vertex radius, which widens the
 * coordinate clustering tolerance until neighbouring black grid lines merge into one
 * boundary: the rows collapse and stray white edges become extra columns.</p>
 *
 * <p>The synthetic page below has a 4 x 3 black grid (72 pt row pitch, 120 pt column
 * pitch, 0.5 pt lines) and two 2.46 pt white stripes inside every row, painted before the
 * grid is stroked. The expected result comes from this design, not from the current
 * output: one table with 4 rows and 3 columns, and one text per cell.</p>
 */
class WhiteLineTableBorderTest {

    private static final String NAME = "white-line-table-border";
    private static final int ROWS = 4;
    private static final int COLUMNS = 3;
    private static final float X0 = 72f;
    private static final float Y_TOP = 700f;
    private static final float ROW_HEIGHT = 72f;
    private static final float COLUMN_WIDTH = 120f;
    private static final float LINE_WIDTH = 0.5f;
    private static final float WHITE_STRIPE_THICKNESS = 2.46f;
    private static final float FONT_SIZE = 10f;
    private static final float TEXT_INSET = 6f;
    private static final float BASELINE_OFFSET = 3f;

    @Test
    void tableWithWhiteCellFillsKeepsItsGridRowsAndColumns() throws IOException {
        Path directory = TestSamples.emptyDirectory("white-line-table-border");
        Path pdf = directory.resolve(NAME + ".pdf");
        writeSample(pdf);

        Config config = new Config();
        config.setOutputFolder(directory.toString());
        config.setGenerateJSON(true);
        config.setThreads(1);
        DocumentProcessor.processFile(pdf.toString(), config);

        JsonNode root = new ObjectMapper().readTree(directory.resolve(NAME + ".json").toFile());
        List<JsonNode> tables = new ArrayList<>();
        collectTables(root, tables);

        assertThat(tables).as("one lattice table for the black grid").hasSize(1);
        JsonNode table = tables.get(0);
        JsonNode content = table.path("content");
        assertThat(content.isArray()).as("lattice table cells").isTrue();
        assertThat(content.size()).as("rows of the black grid").isEqualTo(ROWS);
        for (int row = 0; row < ROWS; row++) {
            JsonNode cells = content.get(row);
            assertThat(cells.size()).as("cells of grid row " + (row + 1)).isEqualTo(COLUMNS);
            for (int column = 0; column < COLUMNS; column++) {
                JsonNode cell = cells.get(column);
                assertThat(cell.path("row_len").asInt()).isEqualTo(1);
                assertThat(cell.path("column_len").asInt()).isEqualTo(1);
                List<String> cellTexts = new ArrayList<>();
                cell.path("text").forEach(text -> cellTexts.add(text.asText()));
                assertThat(cellTexts).as("text of cell (" + (row + 1) + "," + (column + 1) + ")")
                    .containsExactly(text(row + 1, column + 1));
            }
        }
    }

    private static void writeSample(Path pdf) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                drawWhiteCellFills(content);
                drawBlackGrid(content);
                drawText(content);
            }
            document.save(pdf.toFile());
        }
    }

    /** Paints white stripes inside every row before the grid is stroked, as the reported documents do. */
    private static void drawWhiteCellFills(PDPageContentStream content) throws IOException {
        float right = X0 + COLUMNS * COLUMN_WIDTH;
        content.setNonStrokingColor(1f, 1f, 1f);
        for (int row = 0; row < ROWS; row++) {
            float rowTop = Y_TOP - row * ROW_HEIGHT;
            // Two text-line stripes per row, 2.46 pt thick, spanning the whole grid width so
            // they cross the vertical black lines (the width the reported documents use).
            content.addRect(X0 + 4f, rowTop - 36f, right - X0 - 8f, WHITE_STRIPE_THICKNESS);
            content.addRect(X0 + 4f, rowTop - 60f, right - X0 - 8f, WHITE_STRIPE_THICKNESS);
        }
        content.fill();
    }

    private static void drawBlackGrid(PDPageContentStream content) throws IOException {
        float right = X0 + COLUMNS * COLUMN_WIDTH;
        float bottom = Y_TOP - ROWS * ROW_HEIGHT;
        content.setStrokingColor(0f, 0f, 0f);
        content.setLineWidth(LINE_WIDTH);
        for (int row = 0; row <= ROWS; row++) {
            float y = Y_TOP - row * ROW_HEIGHT;
            content.moveTo(X0, y);
            content.lineTo(right, y);
        }
        for (int column = 0; column <= COLUMNS; column++) {
            float x = X0 + column * COLUMN_WIDTH;
            content.moveTo(x, Y_TOP);
            content.lineTo(x, bottom);
        }
        content.stroke();
    }

    private static void drawText(PDPageContentStream content) throws IOException {
        content.setNonStrokingColor(0f, 0f, 0f);
        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), FONT_SIZE);
        for (int row = 1; row <= ROWS; row++) {
            for (int column = 1; column <= COLUMNS; column++) {
                content.beginText();
                content.newLineAtOffset(X0 + (column - 1) * COLUMN_WIDTH + TEXT_INSET,
                    Y_TOP - row * ROW_HEIGHT + (ROW_HEIGHT - FONT_SIZE) / 2f + BASELINE_OFFSET);
                content.showText(text(row, column));
                content.endText();
            }
        }
    }

    private static String text(int row, int column) {
        return "R" + row + "C" + column;
    }

    private static void collectTables(JsonNode node, List<JsonNode> tables) {
        if ("lattice_table".equals(node.path("item_type").asText())) {
            tables.add(node);
        }
        node.elements().forEachRemaining(child -> collectTables(child, tables));
    }
}
