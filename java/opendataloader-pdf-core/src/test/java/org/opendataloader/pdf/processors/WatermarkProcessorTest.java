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

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.util.Matrix;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opendataloader.pdf.api.Config;
import org.opendataloader.pdf.containers.StaticLayoutContainers;
import org.verapdf.tools.StaticResources;
import org.verapdf.wcag.algorithms.entities.IObject;
import org.verapdf.wcag.algorithms.entities.content.TextChunk;
import org.verapdf.wcag.algorithms.entities.geometry.BoundingBox;
import org.verapdf.wcag.algorithms.semanticalgorithms.containers.StaticContainers;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link WatermarkProcessor}.
 *
 * <p>The chunk-level cases pin the slant classification; the PDF cases run the filter through
 * the real extraction pipeline, so they also pin the place in the pipeline where the filter
 * runs (before {@code TextProcessor.mergeCloseTextChunks}).</p>
 */
class WatermarkProcessorTest {

    private static final double FONT_SIZE = 15;

    @TempDir
    Path tempDir;

    @AfterEach
    void closeCurrentPdf() throws IOException {
        org.verapdf.pd.PDDocument document = StaticResources.getDocument();
        if (document != null) {
            document.close();
        }
        StaticResources.clear();
        StaticContainers.updateContainers(null);
        StaticLayoutContainers.clearContainers();
    }

    @Test
    void diagonalSlantIsTheOnlySlantClassifiedAsWatermark() {
        assertTrue(WatermarkProcessor.isDiagonalText(chunk(30)), "30 degrees is the tiled watermark slant");
        assertTrue(WatermarkProcessor.isDiagonalText(chunk(45)), "45 degrees is diagonal");
        assertTrue(WatermarkProcessor.isDiagonalText(chunk(-30)), "the slant sign does not matter");
        assertTrue(WatermarkProcessor.isDiagonalText(chunk(135)), "135 degrees is diagonal");

        assertFalse(WatermarkProcessor.isDiagonalText(chunk(0)), "body text is horizontal");
        assertFalse(WatermarkProcessor.isDiagonalText(chunk(180)), "reversed body text is horizontal");
        assertFalse(WatermarkProcessor.isDiagonalText(chunk(-180)), "reversed body text is horizontal");
        assertFalse(WatermarkProcessor.isDiagonalText(chunk(90)), "rotated table headers are vertical");
        assertFalse(WatermarkProcessor.isDiagonalText(chunk(-90)), "rotated table headers are vertical");

        assertFalse(WatermarkProcessor.isDiagonalText(chunk(0.4)), "a slightly skewed baseline stays horizontal");
        assertFalse(WatermarkProcessor.isDiagonalText(chunk(89.5)), "a slightly off-square baseline stays vertical");
    }

    @Test
    void filterRemovesDiagonalChunksAndKeepsTheRest() {
        List<IObject> contents = new ArrayList<>(Arrays.asList(
                chunk(0, "horizontal"),
                chunk(90, "vertical"),
                chunk(30, "watermark"),
                chunk(-30, "watermark")
        ));

        WatermarkProcessor.filterWatermarks(0, contents);

        assertEquals(4, contents.size(), "the list keeps its size; removed chunks become null");
        assertNotNull(contents.get(0), "horizontal text stays");
        assertNotNull(contents.get(1), "vertical text stays");
        assertNull(contents.get(2), "diagonal text is removed");
        assertNull(contents.get(3), "diagonal text is removed");
    }

    @Test
    void filterOnUnrotatedPageLeavesContentsUntouched() {
        List<IObject> contents = new ArrayList<>(Arrays.asList(chunk(0, "body"), chunk(90, "header")));

        WatermarkProcessor.filterWatermarks(0, contents);

        assertNotNull(contents.get(0));
        assertNotNull(contents.get(1));
    }

    @Test
    void sparsePageStillLosesItsWatermark() {
        List<IObject> contents = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            contents.add(chunk(30, "watermark"));
        }
        for (int i = 0; i < 6; i++) {
            contents.add(chunk(0, "signature"));
        }

        WatermarkProcessor.filterWatermarks(0, contents);

        for (int i = 0; i < 16; i++) {
            assertNull(contents.get(i), "a tiled watermark is removed even on a sparse page");
        }
        for (int i = 16; i < 22; i++) {
            assertNotNull(contents.get(i), "the page's own text stays");
        }
    }

    @Test
    void pageWhoseTextIsEntirelyDiagonalIsLeftAlone() {
        List<IObject> contents = new ArrayList<>(Arrays.asList(
                chunk(30, "skewed"), chunk(31, "skewed"), chunk(29, "skewed")));

        WatermarkProcessor.filterWatermarks(0, contents);

        assertNotNull(contents.get(0), "a page rotated as a whole is not a watermarked page");
        assertNotNull(contents.get(1));
        assertNotNull(contents.get(2));
    }

    @Test
    void diagonalShareAtTheThresholdIsTreatedAsRotatedPage() {
        List<IObject> contents = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            contents.add(chunk(30, "skewed"));
        }
        contents.add(chunk(0, "body"));

        WatermarkProcessor.filterWatermarks(0, contents);

        for (int i = 0; i < 10; i++) {
            assertNotNull(contents.get(i), "90% diagonal is the boundary of a rotated page");
        }
    }

    @Test
    void extractionDropsDiagonalWatermarkAndKeepsBodyText() throws IOException {
        Path pdf = writePdf("watermark.pdf");

        Config config = new Config();
        config.setOutputFolder(tempDir.toString());
        config.setImageOutput("off");

        String output = DocumentProcessor.extractContents(pdf.toString(), config).getContents().toString();

        assertTrue(output.contains("BODY-TEXT-MARKER"), "Body text must survive the filter: " + output);
        assertFalse(output.contains("WATERMARK-MARKER"), "The diagonal run must be filtered out: " + output);
    }

    @Test
    void contentSafetyOffKeepsTheDiagonalWatermark() throws IOException {
        Path pdf = writePdf("watermark-kept.pdf");

        Config config = new Config();
        config.setOutputFolder(tempDir.toString());
        config.setImageOutput("off");
        config.getFilterConfig().setFilterWatermark(false);

        String output = DocumentProcessor.extractContents(pdf.toString(), config).getContents().toString();

        assertTrue(output.contains("BODY-TEXT-MARKER"), "Body text must survive: " + output);
        assertTrue(output.contains("WATERMARK-MARKER"),
                "Disabling the filter must keep the diagonal run: " + output);
    }

    /**
     * Writes a one-page PDF with horizontal body text and a diagonal run drawn twice, the way
     * a tiled text watermark is painted.
     */
    private Path writePdf(String fileName) throws IOException {
        Path pdf = tempDir.resolve(fileName);
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
                writeText(stream, font, "BODY-TEXT-MARKER", 0, 72, 700);
                writeText(stream, font, "WATERMARK-MARKER", 30, 150, 300);
                writeText(stream, font, "WATERMARK-MARKER", 30, 300, 450);
            }
            document.save(pdf.toFile());
        }
        return pdf;
    }

    private static void writeText(PDPageContentStream stream, PDType1Font font, String value,
                                  double slantDegrees, float x, float y) throws IOException {
        stream.beginText();
        stream.setFont(font, (float) FONT_SIZE);
        stream.setTextMatrix(Matrix.getRotateInstance(Math.toRadians(slantDegrees), x, y));
        stream.showText(value);
        stream.endText();
    }

    private static TextChunk chunk(double slantDegrees) {
        return chunk(slantDegrees, "value");
    }

    private static TextChunk chunk(double slantDegrees, String value) {
        TextChunk chunk = new TextChunk(new BoundingBox(0, 10, 10, 100, 25), value, FONT_SIZE, 10);
        chunk.setSlantDegree(slantDegrees);
        return chunk;
    }
}
