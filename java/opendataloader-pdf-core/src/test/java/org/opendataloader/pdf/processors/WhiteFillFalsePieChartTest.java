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
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.opendataloader.pdf.api.Config;
import org.opendataloader.pdf.entities.content.ShapeChunk;
import org.opendataloader.pdfbox.GetDrawings;
import org.opendataloader.pdf.testsupport.TestSamples;
import org.opendataloader.pdf.utils.ImagesUtils;
import org.verapdf.wcag.algorithms.entities.IObject;
import org.verapdf.wcag.algorithms.entities.content.ImageChunk;
import org.verapdf.wcag.algorithms.entities.geometry.BoundingBox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A table whose cells are painted white must not be turned into a chart screenshot.
 *
 * <p>Reported case: {@code docs/pdf/202612011796031976218077248.pdf}, where the bottom of
 * page 2 and the top of page 3 were replaced by two screenshots. Both screenshots were
 * produced by the pie-chart fallback in {@link ShapeRecognizer}: the PDF paints an
 * explicit white rectangle behind every text line and every table cell, and the
 * corner-clustering of those fill boxes read the shared cell corners as pie wedges. The
 * region the wedges covered reached past the page edge, so the crop also swallowed the
 * table text.</p>
 *
 * <p>Two rules are pinned here:</p>
 * <ul>
 *   <li>a white fill carries no information on a white page — the PDFBox fallback must
 *       not feed white fills to the chart recognition (the artifact-based path already
 *       ignores white strokes, see {@code ShapeRecognizer});</li>
 *   <li>a chart region that reaches past the page edge must be cut back to the page, so
 *       the reported coordinates stay inside the page area.</li>
 * </ul>
 */
class WhiteFillFalsePieChartTest {

    private static final double PAGE_WIDTH = 595.35;
    private static final double PAGE_HEIGHT = 842.0;

    /** Cell edge of the synthetic 2x2 grid (a square keeps the false cluster a square). */
    private static final float CELL = 120.0f;
    private static final float GRID_X = 80.0f;
    private static final float GRID_Y = 60.0f;
    /** Inset of the second (inner) frame of every cell; small enough to share the corner bucket. */
    private static final float INNER_INSET = 0.5f;

    @Test
    void pdfBoxReportsTheFillColourOfAPath() throws IOException {
        Path pdf = TestSamples.emptyDirectory("white-fill-colour").resolve("white-fill-colour.pdf");
        writeTwoColouredRects(pdf);

        try (PDDocument document = Loader.loadPDF(pdf.toFile())) {
            List<GetDrawings.Drawing> drawings = GetDrawings.getDrawings(document.getPage(0), 0);

            List<Integer> fills = new ArrayList<>();
            for (GetDrawings.Drawing drawing : drawings) {
                if (drawing.type == GetDrawings.PaintType.FILL) {
                    fills.add(drawing.fillColor);
                }
            }
            assertThat(fills).containsExactly(0xFFFFFF, 0x000000);
        }
    }

    @Test
    void whiteRgbIsRecognisedAsWhite() {
        assertThat(ShapeRecognizer.isWhiteRgb(0xFFFFFF)).isTrue();
        assertThat(ShapeRecognizer.isWhiteRgb(0xFEFEFE)).isTrue();
        assertThat(ShapeRecognizer.isWhiteRgb(0xF0F0F0)).isFalse();
        assertThat(ShapeRecognizer.isWhiteRgb(0x000000)).isFalse();
        assertThat(ShapeRecognizer.isWhiteRgb(null)).isFalse();
    }

    @Test
    void whiteCellGridIsNotTurnedIntoAPieScreenshot() throws IOException {
        Path directory = TestSamples.emptyDirectory("white-fill-false-pie-chart");
        Path pdf = directory.resolve("white-fill-false-pie-chart.pdf");
        writeWhiteCellGrid(pdf);

        Config config = new Config();
        config.setOutputFolder(directory.toString());
        config.setGenerateJSON(true);
        DocumentProcessor.processFile(pdf.toString(), config);

        JsonNode root = new ObjectMapper().readTree(directory.resolve("white-fill-false-pie-chart.json").toFile());
        JsonNode page = root.path("data").get(0);

        List<JsonNode> images = new ArrayList<>();
        for (JsonNode item : page.path("items")) {
            if ("image".equals(item.path("item_type").asText())) {
                images.add(item);
            }
        }
        assertThat(images)
                .as("white table cells must not be clustered into a pie chart and screenshotted")
                .isEmpty();

        String text = page.toString();
        assertThat(text).contains("R1C1").contains("R1C2").contains("R2C1").contains("R2C2");
    }

    @Test
    void screenshotIsClampedToThePage() {
        List<IObject> pageContents = new ArrayList<>();
        // A pie chart whose region reaches below the page bottom (y-up).
        ShapeChunk pie = new ShapeChunk(new BoundingBox(0, 100, -20, 300, 100),
                ShapeChunk.TYPE_PIE_CHART, new double[]{0.2, 0.4, 0.6}, 4);
        List<IObject> group = Collections.singletonList(pie);
        pageContents.addAll(group);

        CapturingImagesUtils imagesUtils = new CapturingImagesUtils();
        BarChartProcessor.processChartGroups(pageContents, Collections.singletonList(group), imagesUtils, 0,
                ShapeChunk.TYPE_PIE_CHART, PAGE_WIDTH, PAGE_HEIGHT);

        assertThat(imagesUtils.saved).hasSize(1);
        BoundingBox bbox = imagesUtils.saved.get(0).getBoundingBox();
        assertThat(bbox.getBottomY()).isGreaterThanOrEqualTo(0.0);
        assertThat(bbox.getTopY()).isLessThanOrEqualTo(PAGE_HEIGHT);
        assertThat(bbox.getLeftX()).isGreaterThanOrEqualTo(0.0);
        assertThat(bbox.getRightX()).isLessThanOrEqualTo(PAGE_WIDTH);
    }

    @Test
    void chartOutsideThePageIsNotScreenshotted() {
        List<IObject> pageContents = new ArrayList<>();
        // A pie chart that lies completely above the page (y-up).
        ShapeChunk pie = new ShapeChunk(new BoundingBox(0, 100, 900, 300, 1000),
                ShapeChunk.TYPE_PIE_CHART, new double[]{0.2, 0.4, 0.6}, 4);
        List<IObject> group = Collections.singletonList(pie);
        pageContents.addAll(group);

        CapturingImagesUtils imagesUtils = new CapturingImagesUtils();
        BarChartProcessor.processChartGroups(pageContents, Collections.singletonList(group), imagesUtils, 0,
                ShapeChunk.TYPE_PIE_CHART, PAGE_WIDTH, PAGE_HEIGHT);

        assertThat(imagesUtils.saved).isEmpty();
        assertThat(pageContents).containsExactly(pie);
    }

    @Test
    void realWorldSamplesKeepTheirImagesInsideThePage() throws IOException {
        // The reported file plus two more files with the same white-cell false pies.
        for (String name : Arrays.asList("202612011796031976218077248.pdf",
                "201303221781999362299013425.pdf",
                "201612291783002099165049581.pdf")) {
            Path pdf = Paths.get("../../docs/pdf", name);
            Assumptions.assumeTrue(Files.exists(pdf), name + " is not in the sample folder");

            Path directory = TestSamples.emptyDirectory("white-fill-corpus");
            Config config = new Config();
            config.setOutputFolder(directory.toString());
            config.setGenerateJSON(true);
            DocumentProcessor.processFile(pdf.toString(), config);

            JsonNode root = new ObjectMapper().readTree(directory.resolve(baseName(pdf) + ".json").toFile());
            for (JsonNode page : root.path("data")) {
                for (JsonNode item : page.path("items")) {
                    if (!"image".equals(item.path("item_type").asText())) {
                        continue;
                    }
                    assertThat(item.path("y0").asDouble())
                            .as("%s page %s: image top", name, page.path("page_index").asInt())
                            .isGreaterThanOrEqualTo(0.0);
                    assertThat(item.path("y1").asDouble())
                            .as("%s page %s: image bottom", name, page.path("page_index").asInt())
                            .isLessThanOrEqualTo(page.path("height").asDouble());
                }
            }
        }
    }

    @Test
    void realPieChartsSurviveTheWhiteFillFilter() throws IOException {
        // A file with genuine multi-coloured pie charts: they must still be screenshotted.
        Path pdf = Paths.get("../../docs/pdf/202303251679660111823147.pdf");
        Assumptions.assumeTrue(Files.exists(pdf), "202303251679660111823147.pdf is not in the sample folder");

        Path directory = TestSamples.emptyDirectory("white-fill-real-pie");
        Config config = new Config();
        config.setOutputFolder(directory.toString());
        config.setGenerateJSON(true);
        DocumentProcessor.processFile(pdf.toString(), config);

        JsonNode root = new ObjectMapper().readTree(directory.resolve(baseName(pdf) + ".json").toFile());
        int images = 0;
        for (JsonNode page : root.path("data")) {
            for (JsonNode item : page.path("items")) {
                if ("image".equals(item.path("item_type").asText())) {
                    images++;
                }
            }
        }
        assertThat(images).as("genuine pie charts must still be screenshotted").isGreaterThan(0);
    }

    private static String baseName(Path pdf) {
        String name = pdf.getFileName().toString();
        return name.substring(0, name.length() - ".pdf".length());
    }

    /** Writes a page with one white and one black filled rectangle. */
    private static void writeTwoColouredRects(Path pdf) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.setNonStrokingColor(1.0f, 1.0f, 1.0f);
                content.addRect(100, 600, 200, 100);
                content.fill();
                content.setNonStrokingColor(0.0f, 0.0f, 0.0f);
                content.addRect(100, 300, 200, 100);
                content.fill();
            }
            document.save(pdf.toFile());
        }
    }

    /**
     * Writes a page with a 2x2 grid of square cells. Every cell is painted white twice —
     * an outer frame and an inner frame — exactly like the reported file, so the cells
     * share corners and the pie fallback would cluster them into wedges.
     *
     * <p>The single black rule below the grid keeps visible line geometry on the page.
     * Without it the artifact layer has nothing but white shapes, and the shape
     * recognition takes its "no line geometry at all" shortcut instead of the fill-box
     * fallback that produced the reported screenshots.</p>
     */
    private static void writeWhiteCellGrid(Path pdf) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.setNonStrokingColor(1.0f, 1.0f, 1.0f);
                for (int row = 0; row < 2; row++) {
                    for (int column = 0; column < 2; column++) {
                        float x = GRID_X + column * CELL;
                        float y = GRID_Y + row * CELL;
                        content.addRect(x, y, CELL, CELL);
                        content.fill();
                        content.addRect(x + INNER_INSET, y + INNER_INSET, CELL - 2 * INNER_INSET,
                                CELL - 2 * INNER_INSET);
                        content.fill();
                    }
                }
                content.setStrokingColor(0.0f, 0.0f, 0.0f);
                content.setLineWidth(1.0f);
                content.moveTo(GRID_X, 400.0f);
                content.lineTo(GRID_X + 2 * CELL, 400.0f);
                content.stroke();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                for (int row = 0; row < 2; row++) {
                    for (int column = 0; column < 2; column++) {
                        float x = GRID_X + column * CELL + 20;
                        float y = GRID_Y + row * CELL + 55;
                        content.beginText();
                        content.newLineAtOffset(x, y);
                        content.showText("R" + (row + 1) + "C" + (column + 1));
                        content.endText();
                    }
                }
            }
            document.save(pdf.toFile());
        }
    }

    /** Records the screenshots instead of writing them to disk. */
    private static final class CapturingImagesUtils extends ImagesUtils {
        private final List<ImageChunk> saved = new ArrayList<>();

        @Override
        public void saveImageChunk(ImageChunk chunk) {
            saved.add(chunk);
        }
    }
}
