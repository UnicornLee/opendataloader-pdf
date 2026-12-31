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

import org.opendataloader.pdf.containers.StaticLayoutContainers;
import org.opendataloader.pdf.custom.dto.TextInOcrAnalysisResultDto;
import org.opendataloader.pdf.custom.dto.TextInOcrDetailDto;
import org.opendataloader.pdf.custom.entities.Bookmark;
import org.opendataloader.pdf.custom.entities.CustomSemanticParagraph;
import org.opendataloader.pdf.entities.content.ShapeChunk;
import org.opendataloader.pdf.hybrid.ElementMetadata;
import org.opendataloader.pdf.json.CustomOutputResult;
import org.opendataloader.pdf.processors.readingorder.XYCutPlusPlusSorter;
import org.opendataloader.pdf.json.JsonWriter;
import org.opendataloader.pdf.markdown.MarkdownGenerator;
import org.opendataloader.pdf.markdown.MarkdownGeneratorFactory;
import org.opendataloader.pdf.markdown.MarkdownSyntax;
import org.opendataloader.pdf.html.HtmlGenerator;
import org.opendataloader.pdf.html.HtmlGeneratorFactory;
import org.opendataloader.pdf.pdf.PDFWriter;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.opendataloader.pdf.api.Config;
import org.opendataloader.pdfbox.GetDrawings;
import org.opendataloader.pdf.text.TextGenerator;
import org.opendataloader.pdf.utils.ContentSanitizer;
import org.opendataloader.pdf.utils.FileUtils;
import org.opendataloader.pdf.utils.ImagesUtils;
import org.opendataloader.pdf.utils.ProcessingDeadline;
import org.opendataloader.pdf.utils.TextNodeUtils;
import org.opendataloader.pdf.utils.ToUnicodeRepair;
import org.verapdf.as.ASAtom;
import org.verapdf.containers.StaticCoreContainers;
import org.verapdf.cos.COSDictionary;
import org.verapdf.cos.COSObjType;
import org.verapdf.cos.COSObject;
import org.verapdf.cos.COSTrailer;
import org.verapdf.exceptions.InvalidPasswordException;
import org.verapdf.exceptions.LoopedException;
import org.verapdf.gf.model.impl.containers.StaticStorages;
import org.verapdf.gf.model.impl.cos.GFCosInfo;
import org.verapdf.gf.model.impl.sa.GFSAPDFDocument;
import org.verapdf.parser.PDFFlavour;
import org.verapdf.pd.PDDocument;
import org.verapdf.tools.StaticResources;
import org.verapdf.wcag.algorithms.entities.IDocument;
import org.verapdf.wcag.algorithms.entities.IObject;
import org.verapdf.wcag.algorithms.entities.SemanticHeaderOrFooter;
import org.verapdf.wcag.algorithms.entities.SemanticTOC;
import org.verapdf.wcag.algorithms.entities.SemanticTOCI;
import org.verapdf.wcag.algorithms.entities.SemanticTextNode;
import org.verapdf.wcag.algorithms.entities.content.IChunk;
import org.verapdf.wcag.algorithms.entities.content.ImageChunk;
import org.verapdf.wcag.algorithms.entities.content.LineArtChunk;
import org.verapdf.wcag.algorithms.entities.content.LineChunk;
import org.verapdf.wcag.algorithms.entities.content.LinesCollection;
import org.verapdf.wcag.algorithms.entities.content.TextChunk;
import org.verapdf.wcag.algorithms.entities.content.TextLine;
import org.verapdf.wcag.algorithms.entities.geometry.BoundingBox;
import org.verapdf.wcag.algorithms.entities.lists.ListItem;
import org.verapdf.wcag.algorithms.entities.lists.PDFList;
import org.verapdf.wcag.algorithms.entities.tables.TableBordersCollection;
import org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorder;
import org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorderCell;
import org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorderRow;
import org.verapdf.wcag.algorithms.semanticalgorithms.consumers.LinesPreprocessingConsumer;
import org.verapdf.wcag.algorithms.semanticalgorithms.containers.StaticContainers;
import org.verapdf.xmp.containers.StaticXmpCoreContainers;

import org.opendataloader.pdf.exceptions.InvalidPdfFileException;
import org.opendataloader.pdf.exceptions.TempDirectoryNotWritableException;
import org.opendataloader.pdf.exceptions.ProcessingTimeoutException;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import javax.imageio.ImageIO;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Main processor for PDF document analysis and output generation.
 * Coordinates the extraction, processing, and generation of various output formats.
 */
public class DocumentProcessor {
    private static final Logger LOGGER = Logger.getLogger(DocumentProcessor.class.getCanonicalName());

    /** Garbage text ratio that triggers full-page OCR fallback for a page. */
    private static final double OCR_FALLBACK_GARBAGE_RATIO_THRESHOLD = 0.5;
    /** DPI used when rendering a page image for fallback OCR. */
    private static final float OCR_FALLBACK_RENDER_DPI = 300.0f;
    /**
     * Short-and-narrow {@code LineArtChunk} count above which per-page formula
     * recognition is skipped in the chart/formula loop. Pages that exceed this
     * threshold are typically dense scanned graphics (e.g. photo / signature /
     * seal blocks) where {@link LineArtProcessor#haveFormulas} degenerates to
     * its worst case (multi-minute per-page runtime on large scanned pages,
     * see docs/memory/2026-09-15). Keep the threshold high enough that real
     * formula-bearing pages still get scanned; tune with a regression set.
     */
    private static final long FORMULA_SCAN_LINE_ART_CHUNK_LIMIT = 20L;

    /**
     * Tracks the temp file produced by {@link #tryRepairPdfWithPdfBox} so
     * {@link #closePdfResources} can delete it promptly. The file is also
     * registered with {@code File#deleteOnExit} as a safety net for
     * JVMs that crash before reaching the cleanup step.
     */
    private static File repairedPdfTempFile;

    /**
     * Tracks the temp file produced by {@link #repairBrokenToUnicodeIfNeeded}
     * when a document's fonts carry a malformed ToUnicode CMap. Deleted by
     * {@link #closePdfResources} (and by {@code File#deleteOnExit} as a net for
     * JVMs that crash before cleanup), mirroring {@link #repairedPdfTempFile}.
     */
    private static File toUnicodeRepairedTempFile;

    /**
     * Releases PDF resources to prevent file locks and memory leaks.
     * - Closes PDDocument to free OS file handles (required for file deletion)
     * - Clears static containers to remove lingering references
     * Should always be called in a finally block.
     */
    private static void closePdfResources() {
        clearCleanupStep("PDDocument", () -> {
            PDDocument document = StaticResources.getDocument();
            if (document != null) {
                document.close();
            }
        });
        // The repaired-PDF temp file may still be held by veraPDF's
        // SeekableInputStream, so close the PDDocument first (step above)
        // before deleting the file. Always null-out the static field so a
        // future invocation does not try to delete a file the current
        // shutdown already removed (or that belongs to a different run).
        clearCleanupStep("RepairedPdfTempFile", DocumentProcessor::deleteRepairedPdfTempFile);
        clearCleanupStep("ToUnicodeRepairedPdfTempFile", DocumentProcessor::deleteToUnicodeRepairedTempFile);
        clearCleanupStep("ImagesUtils", StaticContainers::closeImagesUtils);

        clearCleanupStep("StaticResources", StaticResources::clear);
        clearCleanupStep("StaticContainers", () -> StaticContainers.updateContainers(null));
        clearCleanupStep(
            "GFStaticContainers",
            org.verapdf.gf.model.impl.containers.StaticContainers::clearAllContainers
        );
        clearCleanupStep("StaticLayoutContainers", StaticLayoutContainers::clearContainers);
        clearCleanupStep("StaticStorages", StaticStorages::clearAllContainers);
        clearCleanupStep("StaticCoreContainers", StaticCoreContainers::clearAllContainers);
        clearCleanupStep("StaticXmpCoreContainers", StaticXmpCoreContainers::clearAllContainers);
    }

    /**
     * Releases the PDF resources of one extraction (see {@link ExtractionResult#close()}).
     *
     * <p>While the static containers hold another document, a later extraction owns them. Then
     * this method only closes the document, on a new thread, and does not clear the static
     * containers. veraPDF {@code PDDocument.close()} also clears {@code StaticResources}, so
     * closing the earlier document on this thread would break the later one.
     *
     * @param document the document of the extraction; a second close does not close the file again
     */
    static void closePdfResources(PDDocument document) {
        if (anotherDocumentIsCurrent(document)) {
            if (document != null) {
                closeOnNewThread(document);
            }
            return;
        }
        if (document != null) {
            clearCleanupStep("PDDocument", document::close);
        }
        closePdfResources();
    }

    /**
     * Closes the document of a tagging result. This method is internal: it is public only so that
     * {@link org.opendataloader.pdf.api.TaggingResult#close()} can call it, and callers close a
     * tagging result with that method instead.
     *
     * <p>If another document is current on this thread, the document is closed on a new thread,
     * so the current document keeps its {@code StaticResources}. A failure of that close is logged
     * with its exception. Otherwise the document is closed on this thread, a failure reaches the
     * caller, and veraPDF {@code PDDocument.close()} also clears the {@code StaticResources} of
     * this thread. In both cases the other static containers, such as {@code StaticContainers},
     * are not cleared.
     *
     * @param document the document to close; {@code null} does nothing, and a second close does
     *                 not close the file again
     */
    public static void closeDocument(PDDocument document) {
        if (document == null) {
            return;
        }
        if (anotherDocumentIsCurrent(document)) {
            closeOnNewThread(document);
        } else {
            document.close();
        }
    }

    private static boolean anotherDocumentIsCurrent(PDDocument document) {
        PDDocument current = StaticResources.getDocument();
        return current != null && current != document;
    }

    /**
     * Closes the document on a new thread and waits until it is closed. {@code StaticResources}
     * is thread-local, so the {@code StaticResources.clear()} of veraPDF {@code PDDocument.close()}
     * clears the empty containers of the new thread, not the containers of the calling thread.
     *
     * <p>An interrupt does not stop the wait, so the close has finished when this method returns.
     * The interrupt status of the calling thread is then set again.
     */
    private static void closeOnNewThread(PDDocument document) {
        Thread closer = new Thread(() -> clearCleanupStep("PDDocument", document::close),
            "opendataloader-pdf-close");
        closer.start();
        boolean interrupted = false;
        while (closer.isAlive()) {
            try {
                closer.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Executes a cleanup step safely without interrupting subsequent steps.
     *
     * Each cleanup action is isolated so that a failure in one step
     * does not prevent the remaining cleanup operations from running.
     * Errors are logged for debugging purposes.
     */
    private static void clearCleanupStep(String name, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Error clearing " + name, e);
        }
    }

    /**
     * Processes a PDF file and generates the configured outputs.
     *
     * @param inputPdfName the path to the input PDF file
     * @param config the configuration settings
     * @throws IOException if unable to process the file
     */
    public static void processFile(String inputPdfName, Config config) throws IOException {
        processFileWithResult(inputPdfName, config);
    }

    /**
     * Processes a PDF file and returns a {@link ProcessingResult} containing
     * metadata collected during processing (e.g., hybrid server timings).
     *
     * @param inputPdfName the path to the input PDF file
     * @param config the configuration settings
     * @return processing result with optional metadata
     * @throws IOException if unable to process the file
     */
    public static ProcessingResult processFileWithResult(String inputPdfName, Config config) throws IOException {
        CustomOutputResult customOutput = null;
        try {
            long startTime = System.nanoTime();
            // Phase 1: Extract
            ExtractionResult extraction = extractContents(inputPdfName, config);

            // Phase 2: Output (JSON/MD/HTML/PDF/Text)
            long t0 = System.nanoTime();
            long extractionNs = t0 - startTime;
            customOutput = generateCustomOutputs(inputPdfName, extraction.getContents(), config, extraction.getElementMetadata(),
                extraction.getPageHaveStreamTables(), extraction.getPageHaveFormulas());
            long outputNs = System.nanoTime() - t0;
            String fileName = inputPdfName;
            Map<String, Object> docCustomOptions = config.getCustomOptions();
            if (docCustomOptions != null && docCustomOptions.containsKey("url")
                    && !"".equals(docCustomOptions.get("url"))) {
                fileName = (String) docCustomOptions.get("url");
            }
            LOGGER.log(Level.INFO, "{0} - extraction cost {1}, generating outputs cost {2}, total cost {3}.",
                new Object[]{fileName, formatElapsed(extractionNs), formatElapsed(outputNs),
                    formatElapsed(extractionNs + outputNs)});

            return new ProcessingResult(extraction.getHybridTimings(), extraction.getExtractionNs(), outputNs,
                customOutput.getJsonUrlOrPath(), customOutput.getOcrJsonLocalPath());
        } finally {
            // Always release resources, even if processing threw. closePdfResources
            // logs and swallows per-step failures so cleanup cannot mask the original
            // processing exception.
            closePdfResources();

            // Delete the source PDF after resource release only when OSS upload succeeded
            // and the original file still exists.
            if (customOutput != null && customOutput.isOssUploadSuccess()) {
                try {
                    File inputPdf = new File(inputPdfName);
                    if (inputPdf.exists()) {
                        Files.delete(inputPdf.toPath());
                        LOGGER.log(Level.INFO, "Deleted input PDF after OSS upload: {0}", inputPdfName);
                    }
                } catch (IOException deleteEx) {
                    LOGGER.log(Level.WARNING, "Failed to delete input PDF after OSS upload: " + inputPdfName, deleteEx);
                }
            }
        }
    }

    /**
     * Formats an elapsed time in nanoseconds as readable text: under 60 seconds
     * it prints seconds (1 decimal); at 60 seconds or more it prints
     * "X minutes Y seconds". Used for the processing timing log.
     */
    private static String formatElapsed(long nanos) {
        double totalSeconds = nanos / 1_000_000_000.0;
        if (totalSeconds < 60) {
            return String.format(Locale.ROOT, "%.1f s", totalSeconds);
        }
        long minutes = (long) totalSeconds / 60;
        long seconds = (long) totalSeconds % 60;
        if (minutes >= 60) {
            long hours = minutes / 60;
            long restMinutes = minutes % 60;
            return String.format(Locale.ROOT, "%d hours %d minutes %d seconds", hours, restMinutes, seconds);
        }
        return String.format(Locale.ROOT, "%d minutes %d seconds", minutes, seconds);
    }

    /**
     * Returns the mode (most frequent value) among the non-zero entries of
     * {@code values}. Zeroes are treated as "missing" and ignored. Returns
     * {@code 0.0} when every entry is zero (nothing to infer from).
     */
    private static double modeOfValues(double[] values) {
        Map<Double, Integer> frequency = new HashMap<>();
        for (double value : values) {
            if (value != 0.0) {
                frequency.merge(value, 1, Integer::sum);
            }
        }
        double mode = 0.0;
        int bestCount = 0;
        for (Map.Entry<Double, Integer> entry : frequency.entrySet()) {
            if (entry.getValue() > bestCount) {
                bestCount = entry.getValue();
                mode = entry.getKey();
            }
        }
        return mode;
    }

    /**
     * Run the extraction pipeline only (preprocessing + content extraction + sanitization).
     * Does not generate any output files. The returned {@link ExtractionResult} can be
     * passed to {@link org.opendataloader.pdf.api.AutoTagger} or used to generate
     * specific output formats.
     *
     * <p>Structured processing (headings, lists, tables, captions) is always enabled
     * because auto-tagging and all structured output formats depend on it.
     *
     * <p>The returned result keeps the PDF document open. Close it after its last use,
     * for example with try-with-resources. If this method throws after it opened the document,
     * it releases the document itself, because the caller gets no result to close.
     *
     * @param inputPdfName path to the input PDF file
     * @param config       configuration
     * @return extraction result with contents and timing metadata
     */
    public static ExtractionResult extractContents(String inputPdfName, Config config) throws IOException {
        PDDocument previous = StaticResources.getDocument();
        try {
            return extract(inputPdfName, config);
        } catch (Throwable failure) {
            // Release only the document of this call. If the input fails before preprocessing
            // opens it, the static containers still hold the document of an earlier extraction.
            PDDocument opened = StaticResources.getDocument();
            if (opened != null && opened != previous) {
                closePdfResources(opened);
            }
            throw failure;
        }
    }

    private static ExtractionResult extract(String inputPdfName, Config config) throws IOException {
        long t0 = System.nanoTime();
        preprocessing(inputPdfName, config);
        calculateDocumentInfo();
        Set<Integer> pagesToProcess = getValidPageNumbers(config);
        List<List<IObject>> contents;
        // Per-page stream-table detection flag. Only populated by the default processDocument path;
        // tagged-PDF / hybrid paths do not run detection, so the flag stays null downstream.
        boolean[] pageHaveStreamTables = null;
        // Per-page formula candidate detection flag. Populated in Loop 4 of processDocument;
        // tagged-PDF / hybrid paths do not run that loop, so the flag stays null downstream.
        boolean[] pageHaveFormulas = null;
        if (StaticLayoutContainers.isUseStructTree()) {
            if (config.isHybridEnabled()) {
                // Counterpart to the "no structure tree" warning emitted in preprocessing():
                // here the struct-tree path wins, so the hybrid backend is never called.
                // Warn at this branch (where precedence is resolved) instead of silently
                // dropping the hybrid request (#633).
                LOGGER.log(Level.WARNING, "Both --use-struct-tree and --hybrid were set on a tagged PDF. "
                    + "The structure tree takes precedence, so the hybrid backend was NOT called. "
                    + "A well-tagged PDF already carries reading order and structure; "
                    + "drop --use-struct-tree if you want the hybrid backend instead.");
            }
            contents = TaggedDocumentProcessor.processDocument(inputPdfName, config, pagesToProcess);
        } else if (config.isHybridEnabled()) {
            contents = HybridDocumentProcessor.processDocument(inputPdfName, config, pagesToProcess);
        } else {
            ProcessDocumentResult result = processDocument(inputPdfName, config, pagesToProcess);
            contents = result.getContents();
            pageHaveStreamTables = result.getPageHaveStreamTables();
            pageHaveFormulas = result.getPageHaveFormulas();
        }
        sortContents(contents, config);
        ContentSanitizer contentSanitizer = new ContentSanitizer(config.getFilterConfig().getFilterRules(),
            config.getFilterConfig().isFilterSensitiveData(),
            config.isHalfWidthToFullWidth());
        contentSanitizer.sanitizeContents(contents);
        long extractionNs = System.nanoTime() - t0;

        // Re-key metadata by actual IObject IDs in contents.
        // After enrichment, IObject recognizedStructureIds may differ from transformer-assigned IDs.
        // Match metadata to IObjects by bbox proximity.
        Map<Long, ElementMetadata> rawMetadata = HybridDocumentProcessor.getLastElementMetadata();
        Map<Long, ElementMetadata> remappedMetadata = remapMetadataToContents(rawMetadata, contents);

        return new ExtractionResult(contents, extractionNs, HybridDocumentProcessor.getLastHybridTimings(),
            remappedMetadata, pageHaveStreamTables, pageHaveFormulas, StaticResources.getDocument());
    }

    /**
     * Validates and filters page numbers from config against actual document pages.
     * Logs warnings for pages that don't exist in the document.
     *
     * @param config the configuration containing page selection
     * @return Set of valid 0-indexed page numbers to process, or null for all pages
     */
    private static Set<Integer> getValidPageNumbers(Config config) {
        List<Integer> requestedPages = config.getPageNumbers();
        if (requestedPages.isEmpty()) {
            return null; // null means process all pages
        }

        int totalPages = StaticContainers.getDocument().getNumberOfPages();
        Set<Integer> validPages = new LinkedHashSet<>();
        List<Integer> invalidPages = new ArrayList<>();

        for (Integer page : requestedPages) {
            int zeroIndexed = page - 1; // Convert 1-based to 0-based
            if (zeroIndexed >= 0 && zeroIndexed < totalPages) {
                validPages.add(zeroIndexed);
            } else {
                invalidPages.add(page);
            }
        }

        if (!invalidPages.isEmpty()) {
            LOGGER.log(Level.WARNING,
                "Requested pages {0} do not exist in document (total pages: {1}). Processing only existing pages: {2}",
                new Object[]{invalidPages, totalPages,
                    validPages.stream().map(p -> p + 1).collect(Collectors.toList())});
        }

        if (validPages.isEmpty()) {
            LOGGER.log(Level.WARNING,
                "No valid pages to process. Document has {0} pages but requested: {1}",
                new Object[]{totalPages, requestedPages});
        }

        return validPages;
    }

    @SuppressWarnings("unchecked")
    private static ProcessDocumentResult processDocument(String inputPdfName, Config config, Set<Integer> pagesToProcess) throws IOException {
        String absoluteImagesDirectory = StaticLayoutContainers.getImagesDirectory();
        int totalPages = StaticContainers.getDocument().getNumberOfPages();
        List<List<IObject>> contents = new ArrayList<>(Collections.nCopies(totalPages, null));
        // Per-page stream-table detection flag. Each worker writes its own index,
        // matching the pageWidths / pageHeights pattern (see ForkJoinPool note below).
        final boolean[] pageHaveStreamTables = new boolean[totalPages];
        // Per-page formula candidate detection flag. Populated by the sequential Loop 4
        // (which runs after the ForkJoinPool loops shut down) — see the `haveFormulas`
        // call at the per-page Loop 4 below. Loop 4 is sequential so no per-index write
        // contention; left default `false` for any page the loop doesn't reach.
        final boolean[] pageHaveFormulas = new boolean[totalPages];

        // Capture ALL ThreadLocal state from main thread for propagation to workers
        final var document = StaticContainers.getDocument();
        // Per-page dimensions: non-uniform documents (mixed page sizes / rotation)
        // must not use page 0's width/height for other pages, otherwise per-page
        // coordinate mapping (OCR fallback, stream tables, paragraphs, line-art OCR)
        // is silently offset.
        final double[] pageWidths = new double[totalPages];
        final double[] pageHeights = new double[totalPages];
        for (int pageNumber = 0; pageNumber < totalPages; pageNumber++) {
            BoundingBox pageBoundingBox = getPageBoundingBox(pageNumber);
            pageWidths[pageNumber] = pageBoundingBox != null ? pageBoundingBox.getWidth() : 0.0;
            pageHeights[pageNumber] = pageBoundingBox != null ? pageBoundingBox.getHeight() : 0.0;
        }
        // Zero dimensions mean the page bbox is unavailable. Replace each zero
        // dimension with the mode (most frequent non-zero value) of that
        // dimension across all pages; a page whose width AND height are both
        // zero is additionally logged as a warning since its geometry is
        // completely missing and downstream coordinates will be estimates.
        double modeWidth = modeOfValues(pageWidths);
        double modeHeight = modeOfValues(pageHeights);
        for (int pageNumber = 0; pageNumber < totalPages; pageNumber++) {
            boolean widthMissing = pageWidths[pageNumber] == 0.0;
            boolean heightMissing = pageHeights[pageNumber] == 0.0;
            if (widthMissing && heightMissing) {
                LOGGER.log(Level.WARNING,
                    "Page {0} has zero width and height (no bounding box); using mode values {1} x {2} as fallback.",
                    new Object[]{pageNumber + 1, modeWidth, modeHeight});
            } else if (widthMissing) {
                LOGGER.log(Level.WARNING,
                    "Page {0} has zero width (no bounding box); using mode values |{1}| x {2} as fallback.",
                    new Object[]{pageNumber + 1, modeWidth, pageHeights[pageNumber]});
            } else if (heightMissing) {
                LOGGER.log(Level.WARNING,
                    "Page {0} has zero height (no bounding box); using mode values {1} x |{2}| as fallback.",
                    new Object[]{pageNumber + 1, pageWidths[pageNumber], modeHeight});
            }
            if (widthMissing) {
                pageWidths[pageNumber] = modeWidth;
            }
            if (heightMissing) {
                pageHeights[pageNumber] = modeHeight;
            }
        }
        final var pdDocument = StaticResources.getDocument();
        final var tableBordersCollection = StaticContainers.getTableBordersCollection();
        final var accumulatedNodeMapper = StaticContainers.getAccumulatedNodeMapper();
        final var objectKeyMapper = StaticContainers.getObjectKeyMapper();
        final var linesCollection = StaticContainers.getLinesCollection();
        final boolean keepLineBreaks = StaticContainers.isKeepLineBreaks();
        final boolean isDataLoader = StaticContainers.isDataLoader();
        final var isIgnoreCharsWithoutUnicode = StaticContainers.getIsIgnoreCharactersWithoutUnicode();
        final var textLineSpaceRatio = StaticContainers.getTextLineSpaceRatio();

        // Capture StaticLayoutContainers state (shared mutable — synchronized list for headings)
        final var headings = StaticLayoutContainers.getHeadings();
        final long contentId = StaticLayoutContainers.getCurrentContentId();
        final boolean useStructTree = StaticLayoutContainers.isUseStructTree();
        final var embeddedImageBytesMap = StaticLayoutContainers.getEmbeddedImageBytesMap();
        final var replacementCharRatiosMap = StaticLayoutContainers.getReplacementCharRatiosMap();
        // Share the main thread's image-index counter instance with workers by reference
        // (like the maps above). Image writing runs both on this thread
        // (ImagesUtils#write) and on ForkJoinPool workers (chart/formula loop), so they
        // must stamp from one AtomicInteger; scoping it per-thread keeps concurrent
        // documents from resetting each other's counter mid-extraction.
        final var imageIndexAtomic = StaticLayoutContainers.getImageIndex();
        // Bookmark ThreadLocals added by catalog/page-bookmark feature (commits 9fe705b / fceeb31).
        // Without propagation, worker threads would see null/0 and either NPE or behave as if no
        // bookmark range was set — see CLAUDE.md "StaticLayoutContainers ThreadLocal" gotcha.
        final List<Bookmark> catalogBookmarks = StaticLayoutContainers.getCatalogBookmarks();
        final List<Bookmark> pageBookmarks = StaticLayoutContainers.getPageBookmarks();
        final int catalogBookmarkStartPage = StaticLayoutContainers.getCatalogBookmarkStartPage();
        final int catalogBookmarkEndPage = StaticLayoutContainers.getCatalogBookmarkEndPage();

        // A worker starts with none of the caller's ThreadLocal state, so every
        // value one reads has to be set here; values a worker writes do not.
        // Omitting one fails silently — lost content or an NPE, in parallel mode
        // only.
        final Runnable propagateState = () -> {
            StaticResources.setDocument(pdDocument);
            // veraPDF StaticContainers
            StaticContainers.setDocument(document);
            StaticContainers.setTableBordersCollection(tableBordersCollection);
            StaticContainers.setAccumulatedNodeMapper(accumulatedNodeMapper);
            StaticContainers.setObjectKeyMapper(objectKeyMapper);
            StaticContainers.setLinesCollection(linesCollection);
            StaticContainers.setKeepLineBreaks(keepLineBreaks);
            StaticContainers.setIsDataLoader(isDataLoader);
            StaticContainers.setIsIgnoreCharactersWithoutUnicode(isIgnoreCharsWithoutUnicode);
            StaticContainers.setFileName(inputPdfName);
            StaticContainers.setPassword(config.getPassword());
            // Project StaticLayoutContainers — share the same headings list across workers
            StaticLayoutContainers.setHeadings(headings);
            StaticLayoutContainers.setCurrentContentId(contentId);
            StaticLayoutContainers.setIsUseStructTree(useStructTree);
            StaticLayoutContainers.setEmbeddedImageBytesMap(embeddedImageBytesMap);
            StaticLayoutContainers.setReplacementCharRatiosMap(replacementCharRatiosMap);
            StaticLayoutContainers.setImageIndex(imageIndexAtomic);
            // *Map variants share the main-thread list reference (see CLAUDE.md gotcha); the
            // plain setCatalogBookmarks / setPageBookmarks APIs do clear+addAll copy semantics
            // and would leave each worker seeing its own ThreadLocal-initial LinkedList instead
            // of the main thread's data, defeating the point of propagation.
            StaticLayoutContainers.setCatalogBookmarksMap(catalogBookmarks);
            StaticLayoutContainers.setPageBookmarksMap(pageBookmarks);
            StaticLayoutContainers.setCatalogBookmarkPageRange(catalogBookmarkStartPage, catalogBookmarkEndPage);
            if (textLineSpaceRatio != null) {
                StaticContainers.setTextLineSpaceRatio(textLineSpaceRatio);
            }
        };

        // Pre-fetch all page artifacts on main thread (document access is ThreadLocal)
        List<?>[] pageArtifacts = new List<?>[totalPages];
        for (int i = 0; i < totalPages; i++) {
            pageArtifacts[i] = document.getArtifacts(i);
        }

        // Clamp the configured cap by the page count: a 3-page document gains nothing
        // from an 8-thread pool, and each spare worker costs a Thread plus whatever
        // per-thread state the page tasks initialize.
        int parallelism = Math.max(1, Math.min(config.getThreads(), totalPages));
        ForkJoinPool pool = new ForkJoinPool(parallelism);
        int pagesToProcessCount = (pagesToProcess != null) ? pagesToProcess.size() : totalPages;
        LOGGER.log(Level.INFO, "Processing {0} pages with {1} threads", new Object[]{pagesToProcessCount, parallelism});

        String paddleUrl;
        if (config.getCustomOptions() != null && config.getCustomOptions().containsKey("paddleUrl")) {
            paddleUrl = config.getCustomOptions().get("paddleUrl").toString();
        } else {
            paddleUrl = null;
        }
        boolean basicParseStreamTable;
        if (config.getCustomOptions() != null && config.getCustomOptions().containsKey("basicParseStreamTable")) {
            basicParseStreamTable = Boolean.valueOf(config.getCustomOptions().get("basicParseStreamTable").toString());
        } else {
            basicParseStreamTable = false;
        }
        boolean basicFormulaRecognize;
        if (config.getCustomOptions() != null && config.getCustomOptions().containsKey("basicFormulaRecognize")) {
            basicFormulaRecognize = Boolean.valueOf(config.getCustomOptions().get("basicFormulaRecognize").toString());
        } else {
            basicFormulaRecognize = false;
        }
        boolean isImmediateOcr;
        if (config.getCustomOptions() != null && config.getCustomOptions().containsKey("basicIsImmediateOcr")) {
            isImmediateOcr = Boolean.valueOf(config.getCustomOptions().get("basicIsImmediateOcr").toString());
        } else {
            isImmediateOcr = false;
        }

        // Processing budget armed by the caller through ProcessingDeadline (0 = disabled).
        // Captured once on this thread: the phases below run on ForkJoinPool workers that
        // do NOT inherit the ThreadLocal, so they check this exact absolute deadline instead.
        final long deadline = ProcessingDeadline.snapshot();

        try {
            // Loop 1: ContentFilter per-page (largest bottleneck).
            // Drop unused text/images from veraPDF artifacts by identity, to free memory.
            // Reused non-lines stay. LineChunks are dropped after loop 2.
            // Skipped --pages: null live contents drops non-lines, keeps LineChunks.
            pool.submit(() ->
                IntStream.range(0, totalPages).parallel().forEach(pageNumber -> {
                    try {
                        ProcessingDeadline.check(deadline, "loop1 page " + (pageNumber + 1));
                        propagateState.run();
                        if (shouldProcessPage(pageNumber, pagesToProcess)) {
                            List<IObject> pageContents = ContentFilterProcessor.getFilteredContents(inputPdfName,
                                (List) pageArtifacts[pageNumber], pageNumber, config);
                            contents.set(pageNumber, pageContents);
                            pruneArtifactsToLiveChunks(pageArtifacts[pageNumber], pageContents, pageNumber);
                        } else {
                            contents.set(pageNumber, new ArrayList<>());
                            pruneArtifactsToLiveChunks(pageArtifacts[pageNumber], null, pageNumber);
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
            ).get();

            // Fallback OCR: if initial text extraction is mostly garbage (e.g., broken ToUnicode / FakeFont),
            // render the page and replace contents with Paddle OCR results.
            Set<Integer> ocrFallbackPages = new HashSet<>();
            if (paddleUrl != null && !"".equals(paddleUrl)) {
                for (int pageNumber = 0; pageNumber < totalPages; pageNumber++) {
                    ProcessingDeadline.check(deadline, "ocr-fallback page " + (pageNumber + 1));
                    if (!shouldProcessPage(pageNumber, pagesToProcess)) {
                        continue;
                    }
                    List<IObject> pageContents = contents.get(pageNumber);
                    double replacementRatio = StaticLayoutContainers.getReplacementCharRatio(pageNumber);
                    if (shouldUseOcrFallback(pageContents, pageWidths[pageNumber], pageHeights[pageNumber]) || replacementRatio >= 0.1) {
                        LOGGER.log(Level.WARNING, "Page {0} text extraction is mostly garbled or image-dominant; falling back to full-page OCR.", pageNumber);
                        if (isImmediateOcr) {
                            List<IObject> ocrContents = fallbackOcrPage(inputPdfName, pageNumber, pageWidths[pageNumber], pageHeights[pageNumber], paddleUrl);
                            if (!ocrContents.isEmpty()) {
                                contents.set(pageNumber, ocrContents);
                                ocrFallbackPages.add(pageNumber);
                            }
                        } else {
                            ImageChunk imageChunk = new ImageChunk(new BoundingBox(pageNumber, 0, 0, pageWidths[pageNumber], pageHeights[pageNumber]));
                            contents.set(pageNumber, new ArrayList<>(Collections.singletonList(imageChunk)));
                            ocrFallbackPages.add(pageNumber);
                        }
                    }
                }
            }

            // Hidden text detection: sequential post-processing (requires ContrastRatioConsumer
            // which renders PDF pages — not safe to parallelize due to per-thread PDF file I/O)
            if (config.getFilterConfig().isFilterHiddenText()) {
                for (int pageNumber = 0; pageNumber < totalPages; pageNumber++) {
                    ProcessingDeadline.check(deadline, "hidden-text page " + (pageNumber + 1));
                    if (shouldProcessPage(pageNumber, pagesToProcess)) {
                        List<IObject> pageContents = HiddenTextProcessor.findHiddenText(contents.get(pageNumber), true);
                        contents.set(pageNumber, pageContents);
                        pruneArtifactsToLiveChunks(pageArtifacts[pageNumber], pageContents, pageNumber);
                    }
                }
            }

            if (config.isHalfWidthToFullWidth()) {
                ContentSanitizer halfWidthConverter = new ContentSanitizer(new ArrayList<>(), false, true);
                halfWidthConverter.sanitizeContents(contents);
            }

            // Structured processing is always enabled — auto-tagging needs headings,
            // lists, tables, and captions regardless of output format flags.
            boolean structured = true;

            // ClusterTableProcessor: whole-document (must be sequential)
            if (structured && config.isClusterTableMethod()) {
                new ClusterTableProcessor().processTables(contents);
            }

            new File(config.getOutputFolder()).mkdirs();
            if (!config.isImageOutputOff() && (config.isGenerateHtml() || config.isGenerateMarkdown() || config.isGenerateJSON())) {
                String imagesDirectory;
                if (config.getImageDir() != null && !config.getImageDir().isEmpty()) {
                    imagesDirectory = config.getImageDir();
                } else {
                    String fileName = Paths.get(inputPdfName).getFileName().toString();
                    imagesDirectory = config.getOutputFolder() + File.separator + FileUtils.getBaseName(fileName) + MarkdownSyntax.IMAGES_DIRECTORY_SUFFIX;
                }
                absoluteImagesDirectory = imagesDirectory;
                StaticLayoutContainers.setImagesDirectory(imagesDirectory);
                ImagesUtils imagesUtils = new ImagesUtils();
                imagesUtils.write(contents);
            }

            // De-rotate sideways body text before the line/paragraph grouping below. The
            // rotated runs arrive with a ~90-degree slant and their reading axis on Y; Loop 2/3
            // group text assuming a horizontal reading axis with vertical stacking, which merges
            // the (Y-overlapping) sideways rows into one crammed block. Flattening them into an
            // upright frame here lets the normal grouping produce one line per source row. The
            // flattened body is longer than the portrait page (its reading axis was the page's
            // vertical extent), so the page frame is widened to host it and the wider width is
            // published to the JSON writer (which reads the live crop box) via a per-run registry.
            // Pages without a dominant rotated run are left untouched.
            rotatedPageWidths.get().clear();
            for (int pageNumber = 0; pageNumber < totalPages; pageNumber++) {
                if (!shouldProcessPage(pageNumber, pagesToProcess)) {
                    continue;
                }
                double[] flattened = RotationProcessor.processRotation(contents.get(pageNumber),
                    pageWidths[pageNumber]);
                if (flattened != null) {
                    // The de-rotated body is wider than the portrait page (its reading axis was
                    // the page's vertical extent), so widen the page frame to match; the block is
                    // re-anchored at its original top (see RotationProcessor), so it still fits
                    // within the true page height — leave pageHeights untouched.
                    pageWidths[pageNumber] = flattened[0];
                    rotatedPageWidths.get().put(pageNumber, flattened[0]);
                }
            }

            // Loop 2: TableBorder + TextLine per-page + StreamTable detection (parallelized)
            final String finalImagesDirectory = absoluteImagesDirectory;
            pool.submit(() ->
                IntStream.range(0, totalPages).parallel().forEach(pageNumber -> {
                    ProcessingDeadline.checkUnchecked(deadline, "loop2 page " + (pageNumber + 1));
                    if (!shouldProcessPage(pageNumber, pagesToProcess)) {
                        return;
                    }
                    propagateState.run();
                    List<IObject> pageContents = contents.get(pageNumber);
                    if (structured) {
                        TextDecorationProcessor.processStrikethroughAndUnderlinedText(pageContents, pageNumber, config.isDetectStrikethrough());
                        pageContents = TableBorderProcessor.processTableBorders(pageContents, pageNumber, finalImagesDirectory);
                        pageContents = pageContents.stream().filter(x -> !(x instanceof LineChunk)).collect(Collectors.toList());
                        pageContents = SpecialTableProcessor.detectSpecialTables(pageContents);
                    }
                    pageContents = TextLineProcessor.processTextLines(pageContents, finalImagesDirectory);
                    // Sort pageContents by each element's bounding box topY coordinate
                    // in descending order so the final order runs from top to bottom.
                    pageContents.sort(Comparator.comparingDouble(item -> item.getTopY()));
                    Collections.reverse(pageContents);
                    // Stream-table detection only (skip pages already replaced by fallback OCR to avoid double OCR).
                    // Page contents are NOT rewritten here — the detection flag is the only output, exposed downstream
                    // so consumers can hand stream-table pages to OCR out-of-band (see JsonWriter.writeOcrDetectionJson).
                    if (basicParseStreamTable && paddleUrl != null && !"".equals(paddleUrl) && !ocrFallbackPages.contains(pageNumber)) {
                        try {
                            pageHaveStreamTables[pageNumber] = StreamTableProcessor.haveStreamTables(
                                inputPdfName, pageContents, pageNumber,
                                pageWidths[pageNumber], pageHeights[pageNumber], paddleUrl);
                        } catch (Exception e) {
                            LOGGER.log(Level.WARNING,
                                "haveStreamTables failed for page " + pageNumber + " of " + inputPdfName
                                    + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
                            pageHaveStreamTables[pageNumber] = false;
                        }
                    } else {
                        pageHaveStreamTables[pageNumber] = false;
                    }
                    contents.set(pageNumber, pageContents);
                })
            ).get();

            // Drop the LineChunks from the artifact lists of all pages, also the skipped
            // ones, to free memory. No reader needs them: preprocessing() already filled
            // the LinesCollection of every page (LinesPreprocessingConsumer.findTableBorders),
            // and loop 2 reads only that collection.
            pruneLineChunksFromArtifacts(pageArtifacts, totalPages);

            if (structured) {
                // Cross-page operations (must be sequential)
                HeaderFooterProcessor.processHeadersAndFooters(contents, false);
                // TOC detection is temporarily disabled. It is not yet complete:
                //  - the heuristic has heavy false positives (any line ending in a
                //    bare number is treated as a TOC item), so it can restructure
                //    ordinary body content;
                //  - it never resolves a TOCI target (destination), so the tagged
                //    struct tree cannot emit a valid /Ref and the output is not a
                //    conformant table of contents (PDF/UA-2 clause 8.2.5.8.1).
                // Re-enable once detection precision and target resolution are in
                // place. (Remaining hardening is tracked in the internal tasks tracker.)
                // new TableOfContentsProcessor().processTableOfContents(contents);
                // ListProcessor.processLists(contents, false);
            }

            // Loop 3: Paragraph + Heading per-page (always need ParagraphProcessor for text output)
            pool.submit(() ->
                IntStream.range(0, totalPages).parallel().forEach(pageNumber -> {
                    ProcessingDeadline.checkUnchecked(deadline, "loop3 page " + (pageNumber + 1));
                    if (!shouldProcessPage(pageNumber, pagesToProcess)) {
                        return;
                    }
                    propagateState.run();
                    List<IObject> pageContents = contents.get(pageNumber);
                    pageContents = ParagraphProcessor.processParagraphs(pageContents, pageWidths[pageNumber]);
                    contents.set(pageNumber, pageContents);
                })
            ).get();

            if (structured) {
                pool.submit(() ->
                    IntStream.range(0, totalPages).parallel().forEach(pageNumber -> {
                        ProcessingDeadline.checkUnchecked(deadline, "headings page " + (pageNumber + 1));
                        if (!shouldProcessPage(pageNumber, pagesToProcess)) return;
                        propagateState.run();
                        HeadingProcessor.processHeadings(contents.get(pageNumber), false);
                    })
                ).get();
            }

            boolean paddleEnabled = paddleUrl != null && !"".equals(paddleUrl);
            if (!paddleEnabled) {
                LOGGER.log(Level.INFO, "No OCR service configured; skipping formula recognition to avoid false positives.");
            }
            // Image output ThreadLocal state, captured on the main thread where
            // setImagesDirectory() ran, for propagation to the pool workers below:
            // the chart/formula loop writes image files from worker threads, and
            // StaticLayoutContainers keeps imagesDirectory / imageFormat / embedImages
            // in ThreadLocals that propagateState does not cover.
            final String imagesDirectoryState = StaticLayoutContainers.getImagesDirectory();
            final String imageFormatState = StaticLayoutContainers.getImageFormat();
            final boolean embedImagesState = StaticLayoutContainers.isEmbedImages();
            final Runnable propagateImageState = () -> {
                StaticLayoutContainers.setImagesDirectory(imagesDirectoryState);
                StaticLayoutContainers.setImageFormat(imageFormatState);
                StaticLayoutContainers.setEmbedImages(embedImagesState);
            };
            // Process each page: first chart/flowchart screenshots, then formula screenshots.
            // Parallelized like Loops 1-3: every step below is page-local (shape grouping,
            // chart/flowchart screenshots, formula detection, consecutive-image merge all
            // mutate only this page's contents list), so pages are independent. Image-file
            // naming stays correct on workers because StaticLayoutContainers.imageIndex is
            // a global AtomicInteger, and each worker lazily creates its own veraPDF
            // ImagesUtils (ThreadLocal in veraPDF StaticContainers). Previously this loop
            // was sequential and was the pipeline's worst bottleneck: measured ~11-12
            // minutes for a single scanned page with heavy line-art / formula candidates,
            // versus ~100 pages/second for ordinary pages. The per-page deadline check
            // remains the most important checkpoint in the whole pipeline.
            pool.submit(() ->
                IntStream.range(0, totalPages).parallel().forEach(pageNumber -> {
                    ProcessingDeadline.checkUnchecked(deadline, "chart/formula page " + (pageNumber + 1)
                        + " of " + totalPages + " of " + inputPdfName);
                    propagateState.run();
                    propagateImageState.run();
                    List<IObject> pageContents = contents.get(pageNumber);
                    ImagesUtils imagesUtils = new ImagesUtils();
                    List<IObject> shapeChunks = pageContents.stream()
                        .filter(ShapeChunk.class::isInstance)
                        .collect(Collectors.toList());
                    // Group ShapeChunks in pageContents by intersection.
                    List<List<IObject>> groupedShapeChunks = ShapeRecognizer.groupShapes(shapeChunks);
                    boolean arrowDriven = ShapeRecognizer.containsArrowHeader(shapeChunks);
                    if (groupedShapeChunks != null && !groupedShapeChunks.isEmpty()) {
                        BarChartProcessor.processBarChartGroups(pageContents, groupedShapeChunks, imagesUtils, pageNumber,
                                pageWidths[pageNumber], pageHeights[pageNumber]);
                        PieChartProcessor.processPieChartGroups(pageContents, groupedShapeChunks, imagesUtils, pageNumber,
                                pageWidths[pageNumber], pageHeights[pageNumber]);
                        // Line charts are claimed last: their data path is a plain polyline, and
                        // running after the bar/pie passes keeps chart columns from being read as
                        // one. Must stay before the flowchart pass, whose regular-table veto would
                        // otherwise drop the plot frame the line preprocessing turned into a table.
                        LineChartProcessor.processLineChartGroups(pageContents, groupedShapeChunks, imagesUtils, pageNumber,
                                pageWidths[pageNumber], pageHeights[pageNumber]);
                    }
                    // When the page has arrowheads, the diagram regions are grown from them
                    // instead: the arrows already connect the parts of the diagram, which the
                    // bbox-overlap grouping above routinely misses (a connector that starts or
                    // ends on a plain line bridges nothing as far as shape grouping is
                    // concerned). Pages without any arrowhead keep the grouping above.
                    List<List<IObject>> flowchartGroups = groupedShapeChunks;
                    if (arrowDriven) {
                        List<List<IObject>> arrowGroups = ShapeRecognizer.groupShapesByArrowHeaders(
                            shapeChunks, collectRawLineChunks(pageNumber));
                        if (!arrowGroups.isEmpty()) {
                            flowchartGroups = arrowGroups;
                        }
                    }
                    if (flowchartGroups != null && !flowchartGroups.isEmpty()) {
                        FlowchartProcessor.processFlowchartGroups(pageContents, flowchartGroups, imagesUtils, pageNumber,
                            pageWidths[pageNumber], pageHeights[pageNumber], arrowDriven);
                    }
                    if (paddleEnabled) {
                        long count = countFormulaScanCandidates(pageContents);
                        final int pageOneBased = pageNumber + 1;
                        final long counted = count;
                        LOGGER.log(Level.INFO, () -> displayName(inputPdfName)
                            + " - Page " + pageOneBased
                            + ": LineArtChunk count (height <= 3, width <= 300) in pageContents = "
                            + counted);
                        if (count >= FORMULA_SCAN_LINE_ART_CHUNK_LIMIT) {
                            LOGGER.log(Level.WARNING, () -> displayName(inputPdfName)
                                + " - Page " + pageOneBased
                                + ": skipping formula recognition (LineArtChunk count "
                                + counted + " >= limit " + FORMULA_SCAN_LINE_ART_CHUNK_LIMIT + ")");
                        } else {
                            // Per-page lightweight formula detection (no OCR rewrite). The boolean result
                            // is exposed via the main JSON's `have_formula` field and surfaces as an entry in
                            // `_ocr.json`; this replaces the previous `processLineArtGroups` call here so
                            // pageContents is no longer rewritten by this stage. Callers that need the actual
                            // formula OCR + ImageChunk/TextChunk substitution must invoke
                            // `LineArtProcessor.processLineArtGroups` separately.
                            try {
                                pageHaveFormulas[pageNumber] = LineArtProcessor.haveFormulas(
                                    pageContents, pageNumber, imagesUtils, paddleUrl,
                                    inputPdfName, pageWidths[pageNumber], pageHeights[pageNumber], basicFormulaRecognize);
                            } catch (Exception e) {
                                LOGGER.log(Level.WARNING,
                                    displayName(inputPdfName) + " - haveFormulas failed for page "
                                        + pageOneBased + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(),
                                    e);
                                pageHaveFormulas[pageNumber] = false;
                            }
                        }
                    } else {
                        pageHaveFormulas[pageNumber] = false;
                    }
                    // Vector line-art that no chart / flowchart pass claimed — company
                    // logos, seals, decorative marks. Runs last so those passes get
                    // first refusal, and before ConsecutiveImageProcessor so adjacent
                    // logo and figure screenshots still merge.
                    GraphicRegionProcessor.processGraphicRegions(pageContents, pageNumber, imagesUtils,
                        collectRawLineChunks(pageNumber), pageWidths[pageNumber], pageHeights[pageNumber]);
                    ConsecutiveImageProcessor.processConsecutiveImages(pageContents, pageNumber, imagesUtils);
                })
            ).get();

            // Sequential ID assignment (must be in page order, before CaptionProcessor)
            for (int pageNumber = 0; pageNumber < totalPages; pageNumber++) {
                ProcessingDeadline.check(deadline, "id-assignment page " + (pageNumber + 1));
                if (shouldProcessPage(pageNumber, pagesToProcess)) {
                    setIDs(contents.get(pageNumber));
                }
            }

            // Caption detection runs after setIDs so that recognizedStructureId is available
            // for linking captions to figures/tables
            /*if (structured) {
                for (int pageNumber = 0; pageNumber < totalPages; pageNumber++) {
                    if (shouldProcessPage(pageNumber, pagesToProcess)) {
                        CaptionProcessor.processCaptions(contents.get(pageNumber));
                    }
                }
            }*/

            if (structured) {
                // Cross-page post-processing (must be sequential)
                ProcessingDeadline.check(deadline, "cross-page post-processing");
                ListProcessor.checkNeighborLists(contents);
                TableBorderProcessor.checkNeighborTables(contents);
                HeadingProcessor.detectHeadingsLevels();
                LevelProcessor.detectLevels(contents);
            }
        } catch (Exception e) {
            // Unwrap ForkJoinPool's ExecutionException so the IO message names the real cause
            // (NPE from a missed ThreadLocal propagation, UncheckedIOException from
            // ContentFilterProcessor, RuntimeException from StreamTableProcessor, etc.).
            // Without this, PulsarService only sees "Parallel page processing failed" with no
            // hint at which sub-step failed — making the ELK error.stack_trace field the only
            // way to triage. surfacing the cause class+message here lets Kibana message-only
            // queries narrow it down.
            Throwable cause = (e instanceof ExecutionException && e.getCause() != null) ? e.getCause() : e;
            if (cause instanceof ProcessingTimeoutException) {
                // Budget exhaustion is a controlled abort, not a pipeline defect. Surface the
                // timeout itself so callers (Pulsar consumer) can classify the message as
                // "timed out" and report it as such instead of "broken pipeline".
                // (Explicit cast: this module compiles at source level 11.)
                throw (ProcessingTimeoutException) cause;
            }
            throw new IOException("Parallel page processing failed ("
                    + cause.getClass().getSimpleName() + ": " + cause.getMessage() + ")", e);
        } finally {
            pool.shutdown();
        }
        return new ProcessDocumentResult(contents, pageHaveStreamTables, pageHaveFormulas);
    }

    /**
     * Carries the per-page extraction output alongside the per-page stream-table
     * detection flag so the call site ({@link #extractContents}) can attach the
     * flag to the resulting {@link ExtractionResult} without leaking the array
     * out of the internal pipeline.
     */
    private static final class ProcessDocumentResult {
        private final List<List<IObject>> contents;
        private final boolean[] pageHaveStreamTables;
        private final boolean[] pageHaveFormulas;

        ProcessDocumentResult(List<List<IObject>> contents, boolean[] pageHaveStreamTables,
                              boolean[] pageHaveFormulas) {
            this.contents = contents;
            this.pageHaveStreamTables = pageHaveStreamTables;
            this.pageHaveFormulas = pageHaveFormulas;
        }

        List<List<IObject>> getContents() {
            return contents;
        }

        boolean[] getPageHaveStreamTables() {
            return pageHaveStreamTables;
        }

        boolean[] getPageHaveFormulas() {
            return pageHaveFormulas;
        }
    }

    /**
     * Checks if a page should be processed based on the filter.
     *
     * @param pageNumber 0-indexed page number
     * @param pagesToProcess set of valid page numbers to process, or null for all pages
     * @return true if the page should be processed
     */
    /**
     * Filters ElementMetadata down to entries whose transformer-assigned ID still
     * matches an IObject in the post-enrichment contents. This is deliberately
     * ID-based (not positional): sorting, filtering, and enrichment can reorder
     * or drop IObjects, so positional matching would attach the wrong
     * confidence/source label to an element. IObjects whose ID was rewritten
     * during enrichment simply lose their metadata — preferable to a wrong one.
     */
    private static Map<Long, ElementMetadata> remapMetadataToContents(
            Map<Long, ElementMetadata> rawMetadata, List<List<IObject>> contents) {
        if (rawMetadata == null || rawMetadata.isEmpty()) return Collections.emptyMap();

        Map<Long, ElementMetadata> remapped = new LinkedHashMap<>();
        for (List<IObject> pageContents : contents) {
            for (IObject obj : pageContents) {
                collectMetadata(obj, rawMetadata, remapped);
            }
        }
        return remapped;
    }

    /**
     * Walks an IObject tree and copies any metadata entry keyed by its
     * recognized structure id into {@code remapped}. Containers like
     * {@code ListItem} hold their own children via {@code getContents()}, so
     * a shallow iteration over the top-level page list would miss nested
     * images / pictures — their metadata (ai_score, source label, caption)
     * would silently disappear from the JSON output. We recurse through the
     * containers we actually emit at this level (lists, tables, headers,
     * footers); leaf nodes terminate naturally.
     */
    private static void collectMetadata(IObject obj,
            Map<Long, ElementMetadata> rawMetadata,
            Map<Long, ElementMetadata> remapped) {
        if (obj == null) return;
        Long id = obj.getRecognizedStructureId();
        if (id != null && id != 0L) {
            ElementMetadata meta = rawMetadata.get(id);
            if (meta != null) {
                remapped.put(id, meta);
            }
        }
        // Recurse into every container the JSON serializers walk. This keeps
        // the metadata visibility surface aligned with the serialized tree —
        // any image / picture / heading that ends up in the JSON output also
        // gets its ElementMetadata copied through. Add new container types
        // here when their serializer descends into child IObjects.
        if (obj instanceof org.verapdf.wcag.algorithms.entities.lists.ListItem) {
            for (IObject child : ((org.verapdf.wcag.algorithms.entities.lists.ListItem) obj).getContents()) {
                collectMetadata(child, rawMetadata, remapped);
            }
        } else if (obj instanceof org.verapdf.wcag.algorithms.entities.lists.PDFList) {
            for (org.verapdf.wcag.algorithms.entities.lists.ListItem item :
                    ((org.verapdf.wcag.algorithms.entities.lists.PDFList) obj).getListItems()) {
                collectMetadata(item, rawMetadata, remapped);
            }
        } else if (obj instanceof org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorder) {
            org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorder table =
                (org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorder) obj;
            if (table.isTextBlock()) {
                // Text-block tables serialize as a single anonymous cell. Recurse
                // through the cell IObject itself so its own structureId metadata
                // is captured alongside the children — going straight to
                // getContents() would skip the cell-level entry.
                org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorderCell cell = table.getCell(0, 0);
                if (cell != null) {
                    collectMetadata(cell, rawMetadata, remapped);
                }
            } else {
                for (org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorderRow row : table.getRows()) {
                    for (org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorderCell cell : row.getCells()) {
                        collectMetadata(cell, rawMetadata, remapped);
                    }
                }
            }
        } else if (obj instanceof org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorderCell) {
            for (IObject child : ((org.verapdf.wcag.algorithms.entities.tables.tableBorders.TableBorderCell) obj).getContents()) {
                collectMetadata(child, rawMetadata, remapped);
            }
        } else if (obj instanceof org.verapdf.wcag.algorithms.entities.SemanticHeaderOrFooter) {
            for (IObject child : ((org.verapdf.wcag.algorithms.entities.SemanticHeaderOrFooter) obj).getContents()) {
                collectMetadata(child, rawMetadata, remapped);
            }
        }
    }

    private static boolean shouldProcessPage(int pageNumber, Set<Integer> pagesToProcess) {
        return pagesToProcess == null || pagesToProcess.contains(pageNumber);
    }

    public static CustomOutputResult generateCustomOutputs(String inputPdfName, List<List<IObject>> contents, Config config,
                                       Map<Long, ElementMetadata> elementMetadata,
                                       boolean[] pageHaveStreamTables,
                                       boolean[] pageHaveFormulas) throws IOException {
        return JsonWriter.writeToCustomJson(inputPdfName, config.getOutputFolder(), contents, elementMetadata,
            null, config.isIncludeHeaderFooter(), config, pageHaveStreamTables, pageHaveFormulas);
    }

    /**
     * After content-filter: drop veraPDF artifact entries that are not still
     * referenced from {@code liveContents}, except {@link LineChunk}s. Identity
     * ({@code ==}), not {@code equals}. Unused text/images leave artifacts;
     * reused non-lines stay. Merged/split {@code TextChunk}s are not copied into
     * veraPDF. {@code LineChunk}s are dropped later, by
     * {@link #pruneLineChunksFromArtifacts} after loop 2. This method is only used
     * from the local {@code processDocument} path.
     *
     * @param liveContents filtered page contents, or {@code null} for a skipped
     *                     {@code --pages} page (drop every non-{@link LineChunk})
     */
    @SuppressWarnings("unchecked")
    static void pruneArtifactsToLiveChunks(List<?> artifacts, List<IObject> liveContents,
                                           int pageNumber) {
        if (artifacts == null) {
            return;
        }
        try {
            if (liveContents == null || liveContents.isEmpty()) {
                ((List<Object>) artifacts).removeIf(chunk -> !(chunk instanceof LineChunk));
                return;
            }
            Set<Object> live = Collections.newSetFromMap(new IdentityHashMap<>());
            for (IObject object : liveContents) {
                if (object != null) {
                    live.add(object);
                }
            }
            ((List<Object>) artifacts).removeIf(chunk ->
                !(chunk instanceof LineChunk) && !live.contains(chunk));
        } catch (UnsupportedOperationException e) {
            LOGGER.log(Level.WARNING,
                "Could not prune veraPDF artifacts on page {0}: unmodifiable list",
                pageNumber + 1);
        }
    }

    /**
     * After loop 2 strikethrough: drop every {@link LineChunk} from per-page
     * artifact lists, including skipped pages. Call on the main thread after the
     * parallel loop finishes. {@code LinesCollection} keeps the line rules: it was
     * filled for all pages in {@code preprocessing()}.
     */
    @SuppressWarnings("unchecked")
    static void pruneLineChunksFromArtifacts(List<?>[] pageArtifacts, int totalPages) {
        if (pageArtifacts == null) {
            return;
        }
        for (int pageNumber = 0; pageNumber < totalPages; pageNumber++) {
            List<?> artifacts = pageArtifacts[pageNumber];
            if (artifacts == null) {
                continue;
            }
            try {
                ((List<Object>) artifacts).removeIf(chunk -> chunk instanceof LineChunk);
            } catch (UnsupportedOperationException e) {
                LOGGER.log(Level.WARNING,
                    "Could not prune veraPDF line artifacts on page {0}: unmodifiable list",
                    pageNumber + 1);
            }
        }
    }

    /**
     * Writes the configured output files (JSON/MD/HTML/PDF/Text/images/tagged PDF)
     * from already-extracted contents.
     *
     * <p><strong>Internal API. Do not call directly.</strong> This method is
     * {@code public} only so the {@link org.opendataloader.pdf.api.OutputWriter}
     * facade in the {@code api} package can delegate to it. The signature
     * (notably the {@code List<List<IObject>>} and
     * {@code Map<Long, ElementMetadata>} parameters) is an implementation
     * detail and may change in any release. External callers must use
     * {@link org.opendataloader.pdf.api.OutputWriter#writeOutputs}, which is
     * the stable public API.
     */
    public static void generateOutputs(String inputPdfName, List<List<IObject>> contents, Config config,
                                           Map<Long, ElementMetadata> elementMetadata) throws IOException {
        // Stdout mode: write primary format to stdout, skip file I/O
        if (config.isOutputStdout()) {
            java.io.Writer stdoutWriter = new java.io.BufferedWriter(
                new java.io.OutputStreamWriter(System.out, java.nio.charset.StandardCharsets.UTF_8));
            if (config.isGenerateText()) {
                TextGenerator textGenerator = new TextGenerator(stdoutWriter, config);
                textGenerator.writeToText(contents);
                stdoutWriter.flush();
            } else if (config.isGenerateMarkdown()) {
                MarkdownGenerator markdownGenerator = new MarkdownGenerator(stdoutWriter, config);
                markdownGenerator.writeToMarkdown(contents);
                stdoutWriter.flush();
            }
            // JSON and HTML stdout not yet supported
            return;
        }

        File inputPDF = new File(inputPdfName);
        if (config.isGenerateTaggedPDF()) {
            AutoTaggingProcessor.createTaggedPDF(inputPDF, config.getOutputFolder(),
                StaticResources.getDocument(), contents);
        }
        if (config.isGeneratePDF()) {
            PDFWriter pdfWriter = new PDFWriter();
            pdfWriter.updatePDF(inputPDF, config.getPassword(), config.getOutputFolder(), contents);
        }
        if (config.isGenerateJSON()) {
            JsonWriter.writeToJson(inputPDF, config.getOutputFolder(), contents, elementMetadata,
                    null, config.isIncludeHeaderFooter());
        }
        if (config.isGenerateMarkdown()) {
            try (MarkdownGenerator markdownGenerator = MarkdownGeneratorFactory.getMarkdownGenerator(inputPDF,
                config)) {
                markdownGenerator.writeToMarkdown(contents);
            }
        }
        if (config.isGenerateHtml()) {
            try (HtmlGenerator htmlGenerator = HtmlGeneratorFactory.getHtmlGenerator(inputPDF, config)) {
                htmlGenerator.writeToHtml(contents);
            }
        }
        if (config.isGenerateText()) {
            try (TextGenerator textGenerator = new TextGenerator(inputPDF, config)) {
                textGenerator.writeToText(contents);
            }
        }
    }

    /**
     * Performs preprocessing on a PDF document.
     * Initializes static containers and parses the document structure.
     *
     * @param pdfName the path to the PDF file
     * @param config the configuration settings
     * @throws IOException if unable to read the PDF file, or if the JVM
     *         temporary directory is not writable
     */
    public static void preprocessing(String pdfName, Config config) throws IOException {
        LOGGER.log(Level.INFO, () -> "File name: " + pdfName);
        validateTempDirWritable();
        validatePdfMagicNumber(pdfName);
        updateStaticContainers(config);
        // Repair malformed ToUnicode CMaps before veraPDF decodes any text. A
        // producer defect can map a printable code to a C0 control character
        // (e.g. digits "1"/"2" -> U+0018), which readers faithfully extract and
        // renderers then show as tofu boxes. When a repair is needed this writes
        // a corrected copy to a temp file; otherwise the original path is kept.
        String sourcePdfName = repairBrokenToUnicodeIfNeeded(pdfName);
        PDDocument pdDocument;
        try {
            pdDocument = new PDDocument(sourcePdfName);
        } catch (InvalidPasswordException pw) {
            // Encrypted PDFs are not a content-validity failure — let the
            // password-handling branch in callers (e.g. CLIMain) take over.
            throw pw;
        } catch (IOException | LoopedException cause) {
            // veraPDF is strict about cross-reference validation and refuses
            // some real-world PDFs that PDFBox still reads successfully — the
            // most common symptoms are an empty page tree ("Pages not found")
            // caused by a partially corrupt xref table, and an LoopedException
            // ("XRef loop", an unchecked exception) caused by a /Prev or
            // /XRefStm chain that revisits the same xref offset. If PDFBox can
            // load the file, re-saving it rebuilds the xref on serialization
            // and lets veraPDF parse the result. Any other failure (truncated
            // body, malformed header, encryption wrong, ...) cannot be fixed
            // this way, so we surface a friendly message instead of letting
            // the raw veraPDF exception leak as a stack trace.
            File repaired = tryRepairPdfWithPdfBox(sourcePdfName, cause);
            if (repaired != null) {
                try {
                    pdDocument = new PDDocument(repaired.getAbsolutePath());
                    LOGGER.log(Level.WARNING,
                        "veraPDF could not parse '" + displayName(pdfName)
                            + "' because its xref table was rejected ("
                            + cause.getMessage() + "). PDFBox rebuilt the xref on the fly; "
                            + "processing continues from the repaired copy at '"
                            + repaired.getAbsolutePath() + "'.");
                } catch (IOException | RuntimeException retryCause) {
                    // Repair did not help; drop the temp file and surface
                    // the original cause rather than the after-repair error.
                    // RuntimeException is included because veraPDF signals
                    // xref-chain problems (e.g. LoopedException) unchecked,
                    // so a still-broken repaired copy would otherwise leak.
                    deleteRepairedPdfTempFile();
                    throw new InvalidPdfFileException(
                        "'" + displayName(pdfName) + "' is not a valid PDF file (corrupted or truncated content).",
                        cause);
                }
            } else {
                throw new InvalidPdfFileException(
                    "'" + displayName(pdfName) + "' is not a valid PDF file (corrupted or truncated content).",
                    cause);
            }
        }
        StaticResources.setDocument(pdDocument);
        GFSAPDFDocument document = new GFSAPDFDocument(pdDocument);
//        org.verapdf.gf.model.impl.containers.StaticContainers.setFlavour(Collections.singletonList(PDFAFlavour.WCAG_2_2));
        StaticResources.setFlavour(Collections.singletonList(Objects.equals(pdDocument.getVersion(), 2.0F) ?
            PDFFlavour.WCAG_2_2_PDF_2_0_HUMAN : PDFFlavour.WCAG_2_2_HUMAN));
        StaticStorages.setIsFilterInvisibleLayers(config.getFilterConfig().isFilterHiddenOCG());
        StaticContainers.setDocument(document);
        if (config.isUseStructTree()) {
            document.parseStructureTreeRoot();
            if (document.getTree() != null) {
                StaticLayoutContainers.setIsUseStructTree(true);
            } else {
                StaticLayoutContainers.setIsUseStructTree(false);
                LOGGER.log(Level.WARNING, "The document has no structure tree. The 'use-struct-tree' option will be ignored.");
            }
        }
        StaticContainers.setFileName(pdfName);
        StaticContainers.setPassword(config.getPassword());
        StaticContainers.setIsDataLoader(true);
        StaticContainers.setIsIgnoreCharactersWithoutUnicode(false);
        StaticResources.setIsFontProgramsParsing(true);
        StaticStorages.setIsIgnoreMCIDs(!StaticLayoutContainers.isUseStructTree());
        StaticStorages.setIsAddSpacesBetweenTextPieces(true);
        Double textLineSpaceRatio = config.getSpaceRatio();
        if (textLineSpaceRatio != null) {
            StaticContainers.setTextLineSpaceRatio(textLineSpaceRatio);
        }
        document.parseChunks();
        PathBoxBundle pathBoxes = extractPagePathBoxes(pdfName, pdDocument.getNumberOfPages());
        ShapeRecognizer.recognize(document, pathBoxes.fillBoxes, pathBoxes.curvedClosedPathBoxes);
        removeWhiteLinesFromLinesCollection(document.getNumberOfPages());
        LinesPreprocessingConsumer linesPreprocessingConsumer = new LinesPreprocessingConsumer();
        linesPreprocessingConsumer.findTableBorders();
        /*linesPreprocessingConsumer.getTableBorders().forEach(builders -> builders.forEach(builder -> {
            TableBorder border = new TableBorder(builder);
            boolean badTable = border.isBadTable();
        }));*/
        StaticContainers.setTableBordersCollection(new TableBordersCollection(linesPreprocessingConsumer.getTableBorders()));
    }

    /**
     * Removes white (invisible on the default white page background) line chunks from the
     * {@link LinesCollection} used for table border detection, before the borders are built.
     *
     * <p>Some report generators paint white filled rectangles behind table rows or text.
     * veraPDF reports each such fill as a {@link LineChunk} whose stroke colour is white,
     * and {@code LinesCollection} keeps every line chunk regardless of colour. The table
     * border builder only filters by thickness ({@code width > 5.0} is dropped) and never
     * checks the colour, so white bars take part in the border search. Their thickness
     * widens the vertex radius, which inflates the coordinate clustering tolerance until
     * neighbouring black grid lines merge into one boundary: rows collapse and white edges
     * become extra columns.</p>
     *
     * <p>Only the {@code LinesCollection} is filtered; the page artifacts are left intact so
     * shape recognition, PDF writing and graphic-region detection are unaffected.</p>
     *
     * @param pageCount number of pages in the document
     */
    private static void removeWhiteLinesFromLinesCollection(int pageCount) {
        LinesCollection linesCollection = StaticContainers.getLinesCollection();
        if (linesCollection == null) {
            return;
        }
        for (int pageNumber = 0; pageNumber < pageCount; pageNumber++) {
            linesCollection.getHorizontalLines(pageNumber).removeIf(
                line -> ShapeRecognizer.isWhite(line.getStrokeColor()));
            linesCollection.getVerticalLines(pageNumber).removeIf(
                line -> ShapeRecognizer.isWhite(line.getStrokeColor()));
            linesCollection.getSquares(pageNumber).removeIf(
                line -> ShapeRecognizer.isWhite(line.getStrokeColor()));
        }
    }

    /**
     * Attempts to rescue a PDF that veraPDF rejected but PDFBox can still read.
     *
     * <p>veraPDF's xref validator is strict about cross-reference tables and throws
     * an empty page tree ("Pages not found") for some real-world PDFs — typically
     * downloads with a partially corrupt xref section — even though the body is
     * intact. PDFBox's lenient parser recovers the page tree, and re-saving
     * through PDFBox serializes a fresh xref table on disk. Reloading that copy
     * with veraPDF then succeeds.</p>
     *
     * <p>Only xref-chain symptoms are known to be repairable this way: the
     * "Pages not found" IOException and veraPDF's unchecked {@link LoopedException}
     * ("XRef loop", thrown when a /Prev or /XRefStm chain revisits an offset).
     * Other failures (truncated body, malformed header, wrong password) are
     * unaffected by a re-save, so we ignore them and let the caller surface the
     * original error.</p>
     *
     * <p>The returned file is registered with the JVM {@code deleteOnExit} hook
     * for the long-running case; {@link #preprocessing} additionally deletes it
     * immediately after veraPDF has finished parsing so the temp file does not
     * linger for the lifetime of a server process.</p>
     *
     * @param pdfName the original PDF path that veraPDF rejected
     * @param cause   the exception thrown by veraPDF; used to gate the recovery
     *                on the recoverable symptom only
     * @return the repaired temp file, or {@code null} if recovery was not
     *         applicable or failed
     */
    private static File tryRepairPdfWithPdfBox(String pdfName, Throwable cause) {
        boolean xrefChainFailure = "Pages not found".equals(cause.getMessage())
            || cause instanceof LoopedException;
        if (!xrefChainFailure) {
            // A re-save only fixes xref-related failures. Anything else
            // (truncated body, encrypted, etc.) wastes effort and risks
            // masking the real error.
            return null;
        }
        Path repairedPath = null;
        org.apache.pdfbox.pdmodel.PDDocument boxDoc = null;
        try {
            boxDoc = Loader.loadPDF(new File(pdfName));
            repairedPath = Files.createTempFile("opendataloader-pdf-repaired-", ".pdf");
            File repaired = repairedPath.toFile();
            repaired.deleteOnExit();
            boxDoc.save(repaired);
            // Register for prompt cleanup in closePdfResources(); the
            // deleteOnExit hook above is a safety net for abnormal shutdown.
            repairedPdfTempFile = repaired;
            return repaired;
        } catch (IOException repairFailure) {
            if (repairedPath != null) {
                try {
                    Files.deleteIfExists(repairedPath);
                } catch (IOException deleteFailure) {
                    LOGGER.log(Level.WARNING,
                        "Failed to delete unused repair tmp file: " + repairedPath, deleteFailure);
                }
            }
            LOGGER.log(Level.WARNING,
                "PDFBox-based repair attempt failed for '" + displayName(pdfName) + "': "
                    + repairFailure.getMessage());
            return null;
        } finally {
            if (boxDoc != null) {
                try {
                    boxDoc.close();
                } catch (IOException ignored) {
                    // best-effort close; ignore
                }
            }
        }
    }

    /**
     * Deletes the repaired-PDF temp file produced by
     * {@link #tryRepairPdfWithPdfBox} on a previous call to
     * {@link #preprocessing}, if any, and clears the static reference so
     * the next run starts clean.
     *
     * <p>Idempotent: a second call after the temp file has already been
     * removed is a no-op. Errors during deletion are logged but never
     * propagate — temp-file cleanup must not mask the original processing
     * exception that triggered {@link #closePdfResources}.</p>
     */
    private static void deleteRepairedPdfTempFile() {
        File toDelete = repairedPdfTempFile;
        repairedPdfTempFile = null;
        if (toDelete == null) {
            return;
        }
        try {
            Files.deleteIfExists(toDelete.toPath());
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to delete repaired-PDF temp file: " + toDelete, e);
        }
    }

    /**
     * Repairs malformed {@code /ToUnicode} CMaps before veraPDF parses the
     * document, working around producer defects that map a printable ASCII code
     * to a C0 control character (e.g. the digits {@code 1}/{@code 2} to
     * {@code U+0018}). Such a mapping is faithfully extracted by veraPDF and
     * PDFBox, then rendered as an undrawable "tofu" box (a rectangle with a
     * diagonal line) in Markdown / HTML output.
     *
     * <p>The document is loaded through PDFBox and handed to
     * {@link ToUnicodeRepair#repairBrokenToUnicode(org.apache.pdfbox.pdmodel.PDDocument)}, which rewrites
     * only the offending destinations and leaves every other mapping untouched.
     * When nothing was broken the original path is returned unchanged, so normal
     * documents incur no temp file and no behavior change. When a repair happens
     * the corrected copy is written to a temp file that
     * {@link #closePdfResources} deletes after processing (mirroring
     * {@link #tryRepairPdfWithPdfBox}).</p>
     *
     * <p>Best-effort by design: if PDFBox cannot load or re-save the file, the
     * original path is returned and processing continues exactly as before, so
     * this never turns a recoverable run into a hard failure.</p>
     *
     * @param pdfName the original PDF path
     * @return a repaired temp-file path when any CMap was fixed, otherwise
     *         {@code pdfName} unchanged
     */
    private static String repairBrokenToUnicodeIfNeeded(String pdfName) {
        org.apache.pdfbox.pdmodel.PDDocument boxDoc = null;
        try {
            boxDoc = Loader.loadPDF(new File(pdfName));
            int repairedCount = ToUnicodeRepair.repairBrokenToUnicode(boxDoc);
            if (repairedCount <= 0) {
                return pdfName;
            }
            Path repairedPath = Files.createTempFile("opendataloader-pdf-tu-", ".pdf");
            File repaired = repairedPath.toFile();
            repaired.deleteOnExit();
            try {
                boxDoc.save(repaired);
            } catch (IOException saveFailure) {
                try {
                    Files.deleteIfExists(repairedPath);
                } catch (IOException deleteFailure) {
                    LOGGER.log(Level.WARNING,
                        "Failed to delete unused ToUnicode-repair tmp file: " + repairedPath, deleteFailure);
                }
                LOGGER.log(Level.WARNING,
                    "Failed to save ToUnicode-repaired copy of '" + displayName(pdfName) + "': "
                        + saveFailure.getMessage());
                return pdfName;
            }
            toUnicodeRepairedTempFile = repaired;
            LOGGER.log(Level.WARNING,
                "Repaired malformed ToUnicode CMaps in " + repairedCount + " font(s) of '" + displayName(pdfName)
                    + "' (printable codes mapped to control characters); "
                    + "processing continues from the corrected copy at '" + repaired.getAbsolutePath() + "'.");
            return repaired.getAbsolutePath();
        } catch (IOException | RuntimeException loadFailure) {
            LOGGER.log(Level.FINE,
                "ToUnicode repair skipped for '" + displayName(pdfName) + "'", loadFailure);
            return pdfName;
        } finally {
            if (boxDoc != null) {
                try {
                    boxDoc.close();
                } catch (IOException ignored) {
                    // best-effort close; ignore
                }
            }
        }
    }

    /**
     * Deletes the ToUnicode-repaired temp file produced by
     * {@link #repairBrokenToUnicodeIfNeeded} on a previous call to
     * {@link #preprocessing}, if any, and clears the static reference so the
     * next run starts clean. Idempotent; errors are logged but never propagate,
     * mirroring {@link #deleteRepairedPdfTempFile}.
     */
    private static void deleteToUnicodeRepairedTempFile() {
        File toDelete = toUnicodeRepairedTempFile;
        toUnicodeRepairedTempFile = null;
        if (toDelete == null) {
            return;
        }
        try {
            Files.deleteIfExists(toDelete.toPath());
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to delete ToUnicode-repaired temp file: " + toDelete, e);
        }
    }

    /**
     * Extracts the bounding boxes of closed paths from the raw PDF content stream
     * using PDFBox, per page, in y-up (bottom-left origin) coordinates.
     *
     * <p>These boxes are the fallback source for everything veraPDF's chunk layer
     * loses: filled shapes whose color resolves to nothing (pattern fills) or that are
     * merged into a larger marked-content container, and the rounded-rectangle nodes of
     * a diagram, which exist only as closed curve paths and produce no line geometry at
     * all. Two sources are kept:</p>
     * <ul>
     *   <li>{@code fillBoxes} — closed paths that are filled (former behaviour);</li>
     *   <li>{@code curvedClosedPathBoxes} — closed paths containing curve segments:
     *       the rounded-rectangle node boxes of diagrams.</li>
     * </ul>
     * <p>All boxes are per subpath: a card diagram draws every card as one subpath of
     * a single path, so the overall box of such a path spans the whole diagram.</p>
     *
     * @param pdfName   the PDF file path
     * @param pageCount expected page count (from the already parsed veraPDF document)
     * @return the three box maps by page number (0-based); never null
     */
    private static PathBoxBundle extractPagePathBoxes(String pdfName, int pageCount) {
        PathBoxBundle bundle = new PathBoxBundle();
        try (org.apache.pdfbox.pdmodel.PDDocument boxDocument = Loader.loadPDF(new File(pdfName))) {
            int pages = Math.min(pageCount, boxDocument.getNumberOfPages());
            for (int pageNumber = 0; pageNumber < pages; pageNumber++) {
                List<BoundingBox> fillBoxes = new ArrayList<>();
                List<BoundingBox> curvedClosedPathBoxes = new ArrayList<>();
                try {
                    PDPage page = boxDocument.getPage(pageNumber);
                    for (GetDrawings.Drawing drawing : GetDrawings.getDrawings(page, pageNumber)) {
                        if (!drawing.closePath || drawing.rect == null) {
                            continue;
                        }
                        // PDFBox returns coordinates in PDF user space: origin at the
                        // bottom-left, y increasing upward.  rect.y0 is therefore the
                        // bottom edge and rect.y1 the top edge; no pageHeight flip is
                        // needed.  Previously the values were mirrored, which moved
                        // fallback arrowhead fills to the wrong side of the page and
                        // made the PDFBox fallback fail for merged arrowheads.
                        BoundingBox box = new BoundingBox(pageNumber,
                                drawing.rect.x0, drawing.rect.y0,
                                drawing.rect.x1, drawing.rect.y1);
                        if (drawing.type == GetDrawings.PaintType.FILL
                                || drawing.type == GetDrawings.PaintType.FILL_STROKE) {
                            // White fills are invisible on the default white page
                            // background: they are decorative backgrounds, table row
                            // stripes or table cell plates - never chart elements. The
                            // artifact path already drops such shapes (see
                            // ShapeRecognizer.isWhite); the PDFBox fallback has to do the
                            // same, otherwise a table whose cells are painted white is
                            // clustered into a "pie chart" and replaced by a screenshot.
                            // Only the fill-box branch is filtered: the curved-path
                            // branch below keeps white rounded rectangles, which are
                            // flowchart nodes.
                            if (!ShapeRecognizer.isWhiteRgb(drawing.fillColor)) {
                                fillBoxes.add(box);
                            }
                        }
                        if (!drawing.hasCurve) {
                            continue;
                        }
                        if (drawing.subpathRects.isEmpty()) {
                            curvedClosedPathBoxes.add(box);
                        } else {
                            for (GetDrawings.Rect subRect : drawing.subpathRects) {
                                curvedClosedPathBoxes.add(new BoundingBox(pageNumber,
                                        subRect.x0, subRect.y0, subRect.x1, subRect.y1));
                            }
                        }
                    }
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "Failed to extract path drawings for page " + (pageNumber + 1), e);
                }
                if (!fillBoxes.isEmpty()) {
                    bundle.fillBoxes.put(pageNumber, fillBoxes);
                }
                if (!curvedClosedPathBoxes.isEmpty()) {
                    bundle.curvedClosedPathBoxes.put(pageNumber, curvedClosedPathBoxes);
                }
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to load " + displayName(pdfName) + " for path extraction; "
                    + "arrowheads will rely on artifacts only", e);
        }
        return bundle;
    }

    /** Filled-path and closed curve-path fallback boxes per page, see {@link #extractPagePathBoxes}. */
    private static final class PathBoxBundle {
        private final Map<Integer, List<BoundingBox>> fillBoxes = new HashMap<>();
        private final Map<Integer, List<BoundingBox>> curvedClosedPathBoxes = new HashMap<>();
    }

    /**
     * Verifies the input file contains the PDF magic number ({@code %PDF-})
     * within its first 1024 bytes.
     *
     * <p>ISO 32000-1 §7.5.2 allows the {@code %PDF-} header to appear "near
     * the beginning" of the file rather than strictly at byte 0; real-world
     * PDFs sometimes have a leading UTF-8 BOM or whitespace. A 1024-byte
     * search window matches that tolerance while still rejecting any
     * JPG/PNG/HTML/empty file.
     *
     * @throws InvalidPdfFileException if the magic number is not present
     * @throws IOException if the file cannot be opened or read
     */
    private static void validatePdfMagicNumber(String pdfName) throws IOException {
        Path path = Path.of(pdfName);
        byte[] head;
        try (InputStream in = Files.newInputStream(path)) {
            head = in.readNBytes(1024);
        }
        byte[] marker = "%PDF-".getBytes(StandardCharsets.US_ASCII);
        if (indexOfBytes(head, marker) < 0) {
            throw new InvalidPdfFileException(
                "'" + displayName(pdfName) + "' is not a valid PDF file (missing %PDF- header).");
        }
    }

    /**
     * Verifies the JVM temporary directory is writable.
     *
     * <p>veraPDF streams anything larger than a small in-memory threshold
     * through a temporary file: the Standard 14 font metrics embedded in the
     * jar, embedded font programs, CMaps and decoded content streams all take
     * that path. A PDF stream has no size bound while memory does, so writing
     * to disk is by design and cannot be avoided by buffering.
     *
     * <p>When the temporary directory is not writable those reads fail deep
     * inside veraPDF, where the failure is logged at {@code FINE} and
     * swallowed. Processing then continues on missing data and surfaces as an
     * unrelated {@code NullPointerException}, or — worse — completes with
     * exit code 0 while silently dropping most of the text. Failing up front
     * keeps a broken environment from being reported as a successful run.
     *
     * <p>Runs per file rather than once per JVM. The answer is not stable for
     * the lifetime of the process — {@code java.io.tmpdir} is a mutable system
     * property, and the directory itself can be remounted read-only, filled up
     * or have its permissions revoked. Caching a success would let a
     * long-running embedder latch onto a stale {@code true} and silently return
     * to the very data loss this guards against. One create-and-delete against
     * a working directory is negligible next to parsing a PDF.
     *
     * @throws TempDirectoryNotWritableException if the temporary directory
     *         cannot be written to
     */
    private static void validateTempDirWritable() throws TempDirectoryNotWritableException {
        String tempDir = System.getProperty("java.io.tmpdir");
        try {
            // Resolve java.io.tmpdir explicitly rather than calling the no-arg
            // Files.createTempFile: that one resolves the directory once when the
            // JVM starts, so it would ignore a -Djava.io.tmpdir override applied
            // later and probe a different directory than veraPDF ends up using.
            // RuntimeException covers InvalidPathException from a malformed override.
            Path probe = Files.createTempFile(Path.of(tempDir), "opendataloader-", ".probe");
            // Deleting is part of what is being verified, not just cleanup: veraPDF
            // removes its spill files, so a directory that allows creation but
            // refuses deletion (a sticky bit the process does not own, say) would
            // accumulate one file per stream. Failing here also keeps the probe
            // itself from leaking.
            Files.delete(probe);
        } catch (IOException | RuntimeException e) {
            throw new TempDirectoryNotWritableException(
                "Cannot use the temporary directory '" + tempDir + "'."
                + " PDF processing needs it to read font metrics and decode content streams."
                + " Start Java with -Djava.io.tmpdir=<writable directory>, or grant write"
                + " access to this one. If the Python or Node package starts Java, add that"
                + " option to the JAVA_TOOL_OPTIONS environment variable.", e);
        }
    }

    /**
     * Path.getFileName() returns null for filesystem roots (e.g. {@code C:\}).
     * Fall back to the original input string in that case so the user-facing
     * error message is never empty.
     */
    private static String displayName(String pdfName) {
        Path fileName = Path.of(pdfName).getFileName();
        return fileName != null ? fileName.toString() : pdfName;
    }

    private static int indexOfBytes(byte[] haystack, byte[] needle) {
        if (needle.length == 0 || haystack.length < needle.length) {
            return -1;
        }
        int last = haystack.length - needle.length;
        outer:
        for (int i = 0; i <= last; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static void updateStaticContainers(Config config) {
        StaticResources.clear();
        StaticContainers.updateContainers(null);
        StaticLayoutContainers.clearContainers();
        org.verapdf.gf.model.impl.containers.StaticContainers.clearAllContainers();
        StaticCoreContainers.clearAllContainers();
        StaticXmpCoreContainers.clearAllContainers();
        StaticContainers.setKeepLineBreaks(config.isKeepLineBreaks());
        StaticLayoutContainers.setCurrentContentId(1);
        StaticLayoutContainers.setEmbedImages(config.isEmbedImages());
        StaticLayoutContainers.setImageFormat(config.getImageFormat());
        StaticResources.setPassword(config.getPassword());
    }

    /**
     * Assigns unique IDs to each content object.
     *
     * @param contents the list of content objects
     */
    public static void setIDs(List<IObject> contents) {
        setIDs(contents, false);
    }

    public static void setIDs(List<IObject> contents, boolean isHybridMode) {
        for (IObject object : contents) {
            if (object.getRecognizedStructureId() == null) {
                object.setRecognizedStructureId(StaticLayoutContainers.incrementContentId());
            }
            if (!isHybridMode) {
                setIDsInComplexObject(object);
            }
        }
    }

    public static void setIDsInComplexObject(IObject object) {
        if (object instanceof TableBorder) {
            TableBorder tableBorder = (TableBorder) object;
            for (int rowNumber = 0; rowNumber < tableBorder.getNumberOfRows(); rowNumber++) {
                TableBorderRow row = tableBorder.getRow(rowNumber);
                row.setRecognizedStructureId(StaticLayoutContainers.incrementContentId());
                for (int colNumber = 0; colNumber < tableBorder.getNumberOfColumns(); colNumber++) {
                    TableBorderCell tableBorderCell = row.getCell(colNumber);
                    if (tableBorderCell.getRowNumber() == rowNumber && tableBorderCell.getColNumber() == colNumber) {
                        tableBorderCell.setRecognizedStructureId(StaticLayoutContainers.incrementContentId());
                        setIDs(tableBorderCell.getContents());
                    }
                }
            }
        } else if (object instanceof PDFList) {
            for (ListItem listItem : ((PDFList) object).getListItems()) {
                listItem.setRecognizedStructureId(StaticLayoutContainers.incrementContentId());
                setIDs(listItem.getContents());
            }
        } else if (object instanceof SemanticTOC) {
            for (IObject tocItem : ((SemanticTOC) object).getTOCItems()) {
                if (tocItem instanceof SemanticTOCI) {
                    SemanticTOCI toci = (SemanticTOCI) tocItem;
                    toci.setRecognizedStructureId(StaticLayoutContainers.incrementContentId());
                    setIDs(toci.getContents());
                } else {
                    //
                }
            }
        } else if (object instanceof SemanticHeaderOrFooter) {
            setIDs(((SemanticHeaderOrFooter) object).getContents());
        }
    }

    /**
     * Sets index values for all content objects across all pages.
     *
     * @param contents the document contents organized by page
     */
    public static void setIndexesForDocumentContents(List<List<IObject>> contents) {
        for (List<IObject> pageContents : contents) {
            setIndexesForContentsList(pageContents);
        }
    }

    /**
     * Sets index values for content objects in a list.
     *
     * @param contents the list of content objects
     */
    public static void setIndexesForContentsList(List<IObject> contents) {
        for (int index = 0; index < contents.size(); index++) {
            IObject content = contents.get(index);
            if (!(content instanceof ImageChunk)) {
                content.setIndex(index);
            }
        }
    }

    /**
     * Creates a new list with null objects removed.
     *
     * @param contents the list that may contain null objects
     * @return a new list without null objects
     */
    public static List<IObject> removeNullObjectsFromList(List<IObject> contents) {
        List<IObject> newContents = new ArrayList<>();
        for (IObject content : contents) {
            if (content != null) {
                newContents.add(content);
            }
        }
        return newContents;
    }

    private static void calculateDocumentInfo() {
        PDDocument document = StaticResources.getDocument();
        LOGGER.log(Level.INFO, () -> "Number of pages: " + document.getNumberOfPages());
        COSTrailer trailer = document.getDocument().getTrailer();
        GFCosInfo info = getInfo(trailer);
        LOGGER.log(Level.INFO, () -> "Author: " + (info.getAuthor() != null ? info.getAuthor() : info.getXMPCreator()));
        LOGGER.log(Level.INFO, () -> "Title: " + (info.getTitle() != null ? info.getTitle() : info.getXMPTitle()));
        LOGGER.log(Level.INFO, () -> "Creation date: " + (info.getCreationDate() != null ? info.getCreationDate() : info.getXMPCreateDate()));
        LOGGER.log(Level.INFO, () -> "Modification date: " + (info.getModDate() != null ? info.getModDate() : info.getXMPModifyDate()));
    }

    private static GFCosInfo getInfo(COSTrailer trailer) {
        COSObject object = trailer.getKey(ASAtom.INFO);
        return new GFCosInfo((COSDictionary) (object != null && object.getType() == COSObjType.COS_DICT ? object.getDirectBase() : COSDictionary.construct().get()));
    }

    /**
     * Gets a debug string representation of a text node.
     *
     * @param textNode the text node to describe
     * @return a string with font, size, color, and content information
     */
    public static String getContentsValueForTextNode(SemanticTextNode textNode) {
        return String.format("%s: font %s, text size %.2f, text color %s, text content \"%s\"",
                textNode.getSemanticType().getValue(), textNode.getFontName(),
                textNode.getFontSize(), Arrays.toString(TextNodeUtils.getTextColorOrDefault(textNode)),
                textNode.getValue().length() > 15 ? textNode.getValue().substring(0, 15) + "..." : textNode.getValue());
    }

    /**
     * Checks whether a page needs fallback OCR because either:
     * <ul>
     *   <li>the extracted text is mostly garbage (e.g., missing ToUnicode mappings
     *       yielding {@code (cid:*)} placeholders or Unicode replacement characters);</li>
     *   <li>or images dominate the page (cover more than 80% of the page area), e.g.,
     *       a scanned page with a full-page image and little or no extractable text.</li>
     * </ul>
     */
    /**
     * Counts the short-and-narrow {@code LineArtChunk}s in {@code pageContents}
     * — the candidate set used by {@link LineArtProcessor#haveFormulas}. The
     * count drives the {@link #FORMULA_SCAN_LINE_ART_CHUNK_LIMIT} short-circuit
     * in the chart/formula loop: pages with many such chunks are typically
     * dense scanned graphics where formula recognition degenerates.
     */
    private static long countFormulaScanCandidates(List<IObject> pageContents) {
        return pageContents.stream()
            .filter(c -> c instanceof LineArtChunk && c.getHeight() <= 3 && c.getWidth() <= 300)
            .count();
    }

    /**
     * Collects the page's raw line geometry (thin line chunks and the line chunks of
     * line-art containers, which includes the bbox-only ones).
     *
     * <p>Plain {@link LineChunk}s are dropped from {@code pageContents} earlier in the
     * pipeline, but the arrow-driven diagram growth needs them: they are what connects
     * an arrowhead to the node it points at. Reading them back from the page artifacts
     * keeps the removal of the plain line layer intact. {@link GraphicRegionProcessor}
     * reuses the same read-back for its density gate.</p>
     *
     * @param pageNumber 0-based page number
     * @return the raw lines of the page; never null
     */
    static List<IObject> collectRawLineChunks(int pageNumber) {
        IDocument document = StaticContainers.getDocument();
        if (document == null) {
            return Collections.emptyList();
        }
        List<IChunk> artifacts = document.getArtifacts(pageNumber);
        if (artifacts == null || artifacts.isEmpty()) {
            return Collections.emptyList();
        }
        List<IObject> lines = new ArrayList<>();
        for (IChunk chunk : artifacts) {
            if (chunk instanceof LineChunk) {
                lines.add(chunk);
            } else if (chunk instanceof LineArtChunk) {
                List<LineChunk> children = ((LineArtChunk) chunk).getLineChunks();
                if (children == null || children.isEmpty()) {
                    lines.add(chunk);
                } else {
                    lines.addAll(children);
                }
            }
        }
        return lines;
    }

    private static boolean shouldUseOcrFallback(List<IObject> pageContents, double pageWidth, double pageHeight) {
        if (pageContents == null || pageContents.isEmpty()) {
            return false;
        }
        if (isImageDominantPage(pageContents, pageWidth, pageHeight)) {
            return true;
        }
        int totalChars = 0;
        int garbageChars = 0;
        for (IObject content : pageContents) {
            int[] counts = countTextAndGarbage(content);
            totalChars += counts[0];
            garbageChars += counts[1];
        }
        if (totalChars == 0) {
            return false;
        }
        return (double) garbageChars / totalChars >= OCR_FALLBACK_GARBAGE_RATIO_THRESHOLD;
    }

    private static boolean isImageDominantPage(List<IObject> pageContents, double pageWidth, double pageHeight) {
        if (pageWidth <= 0 || pageHeight <= 0) {
            return false;
        }
        double pageArea = pageWidth * pageHeight;
        double bigImageThreshold = 0.8 * pageArea;
        double removeThreshold = 0.95 * pageArea;

        // Step 1: collect ImageChunks whose area exceeds 80% of the page separately.
        List<ImageChunk> bigImages = new ArrayList<>();
        double maxTopY = Double.NEGATIVE_INFINITY;
        double minBottomY = Double.POSITIVE_INFINITY;
        double remainingImagesArea = 0.0;
        for (IObject content : pageContents) {
            BoundingBox bbox = content.getBoundingBox();
            if (bbox == null || bbox.isEmpty()) {
                continue;
            }
            double area = bbox.getWidth() * bbox.getHeight();
            if (content instanceof ImageChunk) {
                if (area > bigImageThreshold) {
                    bigImages.add((ImageChunk) content);
                    continue;
                }
                remainingImagesArea += area;
            }
            maxTopY = Math.max(maxTopY, bbox.getTopY());
            minBottomY = Math.min(minBottomY, bbox.getBottomY());
        }

        // Step 2: ratio of remaining elements (by vertical span: max topY - min bottomY) and
        // remaining images (by area) relative to the page.
        double remainingElementsHeight = (maxTopY == Double.NEGATIVE_INFINITY || minBottomY == Double.POSITIVE_INFINITY)
                ? 0.0 : Math.max(0.0, maxTopY - minBottomY);
        double remainingElementsRatio = remainingElementsHeight / pageHeight;
        double remainingImagesRatio = remainingImagesArea / pageArea;

        // Step 3: a page is image-dominant when, excluding a full-page scan image,
        // almost nothing else covers the page (<= 40%), or when the remaining images
        // alone cover more than 80% of the page.
        boolean imageDominant = (remainingElementsRatio < 0.4 && !bigImages.isEmpty())
                || remainingImagesRatio > 0.8;

        // Step 4: when not image-dominant, drop ImageChunks covering more than 95%
        // of the page so they are not treated as extractable content downstream.
        if (!imageDominant) {
            pageContents.removeIf(content ->
                    content instanceof ImageChunk && getContentArea(content) > removeThreshold);
        }
        return imageDominant;
    }

    private static double getContentArea(IObject content) {
        BoundingBox bbox = content.getBoundingBox();
        if (bbox == null || bbox.isEmpty()) {
            return 0.0;
        }
        return bbox.getWidth() * bbox.getHeight();
    }

    private static int[] countTextAndGarbage(IObject content) {
        int total = 0;
        int garbage = 0;
        if (content instanceof TextChunk) {
            TextChunk textChunk = (TextChunk) content;
            String value = textChunk.getValue().trim();
            if (value != null) {
                total += value.length();
                if (isGarbageText(value)) {
                    garbage += value.length();
                }
            }
        } else if (content instanceof TextLine) {
            for (TextChunk textChunk : ((TextLine) content).getTextChunks()) {
                int[] counts = countTextAndGarbage(textChunk);
                total += counts[0];
                garbage += counts[1];
            }
        }
        return new int[]{total, garbage};
    }

    private static boolean isGarbageText(String value) {
        return value.contains("(cid:") || value.contains("\uFFFD");
    }

    /**
     * Renders a single PDF page to a temporary PNG and OCRs it via Paddle.
     * Returns OCR-generated {@link TextChunk} objects that replace the page's
     * original extracted contents. If OCR fails, returns an empty list so the
     * caller can keep the original contents.
     */
    private static List<IObject> fallbackOcrPage(String pdfPath, int pageNumber, double sourceWidth,
                                                 double sourceHeight, String paddleUrl) {
        RenderedPage rendered;
        try {
            rendered = renderPageToImage(pdfPath, pageNumber);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to render page " + pageNumber + " for fallback OCR: " + pdfPath, e);
            return Collections.emptyList();
        }
        try {
            TextInOcrAnalysisResultDto resultDto = PaddleOcrProcessor.getPaddleResponse(rendered.imageFile, 1, paddleUrl);
            return convertOcrResultToPageContents(resultDto, pageNumber, sourceWidth, sourceHeight,
                rendered.imageWidth, rendered.imageHeight);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Fallback OCR failed for page " + pageNumber + " of " + pdfPath, e);
            return Collections.emptyList();
        } finally {
            rendered.imageFile.delete();
        }
    }

    private static RenderedPage renderPageToImage(String pdfPath, int pageNumber) throws IOException {
        File source = new File(pdfPath);
        File outputFile = new File(System.getProperty("java.io.tmpdir"),
            source.getName().replaceAll("\\.pdf$", "") + "-page-" + pageNumber + "-fallback.png");
        try (org.apache.pdfbox.pdmodel.PDDocument sourceDoc = Loader.loadPDF(source)) {
            PDFRenderer renderer = new PDFRenderer(sourceDoc);
            BufferedImage pageImage = renderer.renderImageWithDPI(pageNumber, OCR_FALLBACK_RENDER_DPI);
            ImageIO.write(pageImage, "PNG", outputFile);
            return new RenderedPage(outputFile, pageImage.getWidth(), pageImage.getHeight());
        }
    }

    private static List<IObject> convertOcrResultToPageContents(TextInOcrAnalysisResultDto resultDto,
                                                                int pageNumber, double sourceWidth,
                                                                double sourceHeight, int imageWidth,
                                                                int imageHeight) {
        List<IObject> contents = new ArrayList<>();
        if (resultDto == null || resultDto.getDetail() == null || resultDto.getDetail().isEmpty()) {
            return contents;
        }
        for (TextInOcrDetailDto detail : resultDto.getDetail()) {
            if (!"paragraph".equals(detail.getType())) {
                continue;
            }
            String text = detail.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            List<Double> position = detail.getPosition();
            if (position == null || position.size() < 8) {
                continue;
            }
            BoundingBox bbox = ocrPositionToBoundingBox(position, pageNumber, sourceWidth, sourceHeight,
                imageWidth, imageHeight);
            TextChunk textChunk = new TextChunk(text);
            textChunk.setBoundingBox(new BoundingBox(bbox));
            textChunk.setFontSize(resolveOcrFontSize(detail.getOutlineLevel()));
            textChunk.setBaseLine(bbox.getBottomY());
            contents.add(textChunk);
        }
        contents.sort(Comparator.comparingDouble(IObject::getTopY).reversed());
        return contents;
    }

    private static BoundingBox ocrPositionToBoundingBox(List<Double> position, int pageNumber, double sourceWidth,
                                                      double sourceHeight, int imageWidth, int imageHeight) {
        double widthRatio = sourceWidth / imageWidth;
        double heightRatio = sourceHeight / imageHeight;

        double leftX0 = position.get(0) * widthRatio;
        double leftY0 = position.get(1) * heightRatio;
        double leftX1 = position.get(2) * widthRatio;
        double rightY1 = position.get(7) * heightRatio;

        return new BoundingBox(pageNumber, leftX0, sourceHeight - rightY1, leftX1, sourceHeight - leftY0);
    }

    private static double resolveOcrFontSize(Integer outlineLevel) {
        if (outlineLevel == null) {
            return 10D;
        }
        switch (outlineLevel) {
            case 0: return 13D;
            case 1: return 12D;
            case 2: return 11D;
            default: return 10D;
        }
    }

    private static class RenderedPage {
        final File imageFile;
        final int imageWidth;
        final int imageHeight;

        RenderedPage(File imageFile, int imageWidth, int imageHeight) {
            this.imageFile = imageFile;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
        }
    }

    /**
     * Per-run registry of pages whose frame was widened by the de-rotation pass. The rotation
     * pass and the JSON writer run on the same calling thread (processFileWithResult drives
     * extractContents then generateCustomOutputs sequentially), so a ThreadLocal scoped to that
     * thread is naturally reset per document (cleared at the start of the rotation loop) and never
     * leaks across concurrently processed files on other threads.
     */
    private static final ThreadLocal<Map<Integer, Double>> rotatedPageWidths =
        ThreadLocal.withInitial(HashMap::new);

    /**
     * Returns the widened page width recorded for a de-rotated page, or {@code null} when the
     * page kept its native crop-box width (no rotation, or a non-JSON output path). Readers that
     * emit the page frame (the JSON writer) use this instead of the live crop box so the reported
     * width and margins match the coordinates the de-rotated content was flattened into.
     *
     * @param pageNumber the page number (0-indexed)
     * @return the widened width in points, or {@code null} when none was registered
     */
    public static Double getRotatedPageWidth(int pageNumber) {
        return rotatedPageWidths.get().get(pageNumber);
    }

    /**
     * Gets the bounding box for a page.
     *
     * @param pageNumber the page number (0-indexed)
     * @return the page bounding box, or null if not available
     */
    public static BoundingBox getPageBoundingBox(int pageNumber) {
        PDDocument document = StaticResources.getDocument();
        if (document == null) {
            return null;
        }
        double[] cropBox = document.getPage(pageNumber).getCropBox();
        if (cropBox == null) {
            return null;
        }
        return new BoundingBox(pageNumber, cropBox);
    }

    /**
     * Sorts page contents by their bounding box positions.
     *
     * @param contents the list of content objects to sort
     * @return a new sorted list of content objects
     */
    public static List<IObject> sortPageContents(List<IObject> contents) {
        if (contents == null || contents.isEmpty()) {
            return contents;
        }
        List<IObject> sortedContents = new ArrayList<>(contents);
        sortedContents.sort((o1, o2) -> {
            BoundingBox b1 = o1.getBoundingBox();
            BoundingBox b2 = o2.getBoundingBox();
            if (b1 == null && b2 == null) {
                return 0;
            }
            if (b1 == null) {
                return 1;
            }
            if (b2 == null) {
                return -1;
            }

            int cmp;
            cmp = Integer.compare(b1.getPageNumber(), b2.getPageNumber());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(b1.getLastPageNumber(), b2.getLastPageNumber());
            if (cmp != 0) {
                return cmp;
            }

            cmp = Double.compare(b2.getTopY(), b1.getTopY());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Double.compare(b1.getLeftX(), b2.getLeftX());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Double.compare(b1.getBottomY(), b2.getBottomY());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Double.compare(b1.getRightX(), b2.getRightX());
            {
                return cmp;
            }
        });
        return sortedContents;
    }

    /**
     * Sorts document contents according to the configured reading order.
     *
     * @param contents the document contents organized by page
     * @param config the configuration containing reading order settings
     */
    public static void sortContents(List<List<IObject>> contents, Config config) {
        String readingOrder = config.getReadingOrder();

        // xycut: XY-Cut++ sorting (per-page, stateless — safe to parallelize)
        if (Config.READING_ORDER_XYCUT.equals(readingOrder)) {
            int totalPages = StaticContainers.getDocument().getNumberOfPages();
            IntStream pages = IntStream.range(0, totalPages);
            if (config.getThreads() > 1) {
                pages.parallel().forEach(pageNumber ->
                    contents.set(pageNumber, XYCutPlusPlusSorter.sort(contents.get(pageNumber))));
            } else {
                pages.forEach(pageNumber ->
                    contents.set(pageNumber, XYCutPlusPlusSorter.sort(contents.get(pageNumber))));
            }
            return;
        }

        // Log warning for unknown reading order values
        if (!Config.READING_ORDER_OFF.equals(readingOrder)) {
            LOGGER.log(Level.WARNING, "Unknown reading order value ''{0}'', using default ''off''", readingOrder);
        }

        // off: skip sorting (keep PDF COS object order)
    }
}
