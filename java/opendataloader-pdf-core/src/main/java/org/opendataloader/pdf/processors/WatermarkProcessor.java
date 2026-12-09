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

import org.opendataloader.pdf.api.FilterConfig;
import org.verapdf.wcag.algorithms.entities.IObject;
import org.verapdf.wcag.algorithms.entities.content.TextChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Removes text watermarks from the page contents.
 *
 * <p>A watermark painted as text is not recognisable by its characters: it is the same
 * glyphs, at the same size, as body text. What sets it apart is how the producer draws it.
 * The documents this pass targets rotate the whole watermark run, so it reaches the pipeline
 * as a {@code TextChunk} whose baseline is neither horizontal nor vertical. Body text, table
 * cells, headings and footers all arrive with a slant of 0 degrees, and vertical (rotated
 * table header) text with +-90 degrees, so a diagonal slant isolates the watermark without
 * touching them.</p>
 *
 * <p>Example: {@code docs/pdf/202612081796643943416052778.pdf} paints
 * {@code NAFMII综合业务和信息服务平台存续期服务系统} and {@code 交通银行股份有限公司} on pages 2-5,
 * sixteen times per page, at 30 degrees, 15pt STSong-Light, 25% gray. Every other text
 * chunk of that document — 853 chunks over 8 pages — is horizontal.</p>
 *
 * <p>Within a page, the pass is deliberately aggressive: a diagonal run is dropped even when it
 * appears only once, so a document that rotates a single label (an axis caption, a rotated
 * annotation) loses that label together with the watermark. The one exception is a page whose
 * text is almost entirely diagonal — a page rotated as a whole rather than a watermarked page
 * — which is left untouched. Use
 * {@link FilterConfig#setFilterWatermark(boolean)} — or {@code --content-safety-off watermark}
 * on the command line — to switch the pass off for such documents.</p>
 *
 * <p>It must run before {@link TextProcessor#mergeCloseTextChunks(List)}: once the watermark
 * has been merged into a paragraph, the union takes the slant of the paragraph and the
 * watermark can no longer be told apart from the text it was merged with. In the example
 * above, merging turns the diagonal runs into a single heading of the body text plus the
 * watermark, which is what made the extracted Markdown contain both at once.</p>
 */
public class WatermarkProcessor {

    private static final Logger LOGGER = Logger.getLogger(WatermarkProcessor.class.getCanonicalName());

    /**
     * How close to 0 or 180 degrees a baseline may be and still count as horizontal text.
     * Body text that is slightly skewed by the producer stays on the safe side of this value.
     */
    private static final double HORIZONTAL_SLANT_TOLERANCE_DEGREES = 0.5;

    /**
     * How close to 90 degrees a baseline may be and still count as vertical text. Wider than
     * the horizontal tolerance because rotated table headers are frequently set a fraction of
     * a degree off square.
     */
    private static final double VERTICAL_SLANT_TOLERANCE_DEGREES = 1.0;

    /**
     * The share of a page's text chunks that may be diagonal before the page is treated as
     * rotated rather than watermarked.
     *
     * <p>A watermark is a minority layer painted over horizontal body text, so it stays below
     * this share even on a sparse page: the example document reaches 16 of 22 chunks (73%) on
     * its signature page. A page whose text is almost entirely diagonal is a page that was
     * rotated as a whole — a skewed scan whose text layer followed the skew — and removing it
     * would delete the page's content instead of a watermark, so such a page is left alone.</p>
     */
    private static final double ROTATED_PAGE_DIAGONAL_SHARE = 0.9;

    private WatermarkProcessor() {
    }

    /**
     * Removes the diagonal text chunks of one page.
     *
     * <p>Only the page contents are read; nothing is written to the PDF. Removed chunks are
     * set to {@code null} so that the caller can compact the list with
     * {@code DocumentProcessor.removeNullObjectsFromList}, the same contract the neighbouring
     * filter passes use. A page whose text is almost entirely diagonal is skipped, because it
     * is a rotated page rather than a watermarked one.</p>
     *
     * @param pageNumber the page number (0-indexed), used for logging only
     * @param contents the page contents, modified in place
     */
    public static void filterWatermarks(int pageNumber, List<IObject> contents) {
        List<Integer> diagonals = new ArrayList<>();
        int textChunks = 0;
        for (int i = 0; i < contents.size(); i++) {
            IObject object = contents.get(i);
            if (!(object instanceof TextChunk)) {
                continue;
            }
            textChunks++;
            if (isDiagonalText((TextChunk) object)) {
                diagonals.add(i);
            }
        }
        if (diagonals.isEmpty()) {
            return;
        }
        if (diagonals.size() >= textChunks * ROTATED_PAGE_DIAGONAL_SHARE) {
            LOGGER.log(Level.WARNING, "Page {0}: {1} of {2} text chunks are diagonal; "
                            + "the page is rotated rather than watermarked, so nothing was removed",
                    new Object[]{pageNumber + 1, diagonals.size(), textChunks});
            return;
        }
        for (int index : diagonals) {
            contents.set(index, null);
        }
        LOGGER.log(Level.INFO, "Page {0}: removed {1} diagonal text watermark chunk(s)",
                new Object[]{pageNumber + 1, diagonals.size()});
    }

    /**
     * Checks whether a text chunk is painted on a diagonal, the shape a rotated text watermark
     * takes.
     *
     * @param textChunk the chunk to test
     * @return true if the baseline is neither horizontal nor vertical
     */
    static boolean isDiagonalText(TextChunk textChunk) {
        if (textChunk.isHorizontalText() || textChunk.isVerticalText()) {
            return false;
        }
        double slant = Math.abs(textChunk.getSlantDegree());
        if (slant <= HORIZONTAL_SLANT_TOLERANCE_DEGREES
                || Math.abs(slant - 180.0) <= HORIZONTAL_SLANT_TOLERANCE_DEGREES) {
            return false;
        }
        return Math.abs(slant - 90.0) > VERTICAL_SLANT_TOLERANCE_DEGREES;
    }
}
