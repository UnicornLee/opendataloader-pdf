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
package org.opendataloader.pdfbox;

import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.color.PDColor;
import org.apache.pdfbox.pdmodel.graphics.color.PDColorSpace;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceCMYK;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceGray;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceRGB;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.state.PDGraphicsState;

import java.awt.geom.GeneralPath;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Collects vector drawings (stroke / fill / fill+stroke paths) of a page via
 * PDFBox graphics-stream callbacks. Used as a fallback when the veraPDF chunk
 * layer merges filled shapes (e.g. arrowhead triangles) into larger
 * marked-content containers.
 */
public class GetDrawings {

    public enum PaintType {
        STROKE, FILL, FILL_STROKE
    }

    public static class Rect {
        public float x0;
        public float y0;
        public float x1;
        public float y1;
    }

    public static class Drawing {
        public PaintType type;
        public boolean closePath;
        /** True when the path used curve segments (e.g. a rounded rectangle). */
        public boolean hasCurve;
        public Rect rect;
        /**
         * Non-stroking (fill) colour of the path as {@code 0xRRGGBB}, or {@code null}
         * when the colour could not be resolved (pattern / shading fills, exotic colour
         * spaces, or a stroke-only path).
         *
         * <p>The colour lets the callers drop invisible fills: a shape painted white on
         * the default white page background carries no information and is almost always a
         * decorative background or a table cell, not a chart element.</p>
         */
        public Integer fillColor;
        /**
         * Bounding box of every subpath, in the order the path drew them.
         *
         * <p>A diagram of rounded-rectangle cards is typically a single PDF path with one
         * subpath per card, so {@link #rect} spans the whole diagram and is useless as a
         * node box.</p>
         */
        public List<Rect> subpathRects = new ArrayList<>();
    }

    /**
     * Returns all painted paths of the page. Never null.
     */
    public static List<Drawing> getDrawings(PDPage page, int pageNumber) throws IOException {
        Collector collector = new Collector(page);
        collector.processPage(page);
        return collector.drawings;
    }

    private static final class Collector extends PDFGraphicsStreamEngine {

        private final GeneralPath path = new GeneralPath();
        private final List<Drawing> drawings = new ArrayList<>();
        private boolean closed;
        private boolean hasCurve;

        private Collector(PDPage page) {
            super(page);
        }

        @Override
        public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {
            path.moveTo((float) p0.getX(), (float) p0.getY());
            path.lineTo((float) p1.getX(), (float) p1.getY());
            path.lineTo((float) p2.getX(), (float) p2.getY());
            path.lineTo((float) p3.getX(), (float) p3.getY());
            path.closePath();
            closed = true;
        }

        @Override
        public void drawImage(PDImage pdImage) {
        }

        @Override
        public void clip(int windingRule) {
        }

        @Override
        public void moveTo(float x, float y) {
            path.moveTo(x, y);
        }

        @Override
        public void lineTo(float x, float y) {
            path.lineTo(x, y);
        }

        @Override
        public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {
            path.curveTo(x1, y1, x2, y2, x3, y3);
            hasCurve = true;
        }

        @Override
        public Point2D getCurrentPoint() {
            return path.getCurrentPoint();
        }

        @Override
        public void closePath() {
            path.closePath();
            closed = true;
        }

        @Override
        public void endPath() {
            resetPath();
        }

        @Override
        public void strokePath() {
            record(PaintType.STROKE);
        }

        @Override
        public void fillPath(int windingRule) {
            record(PaintType.FILL);
        }

        @Override
        public void fillAndStrokePath(int windingRule) {
            record(PaintType.FILL_STROKE);
        }

        @Override
        public void shadingFill(COSName shadingName) {
        }

        private void record(PaintType type) {
            Drawing drawing = new Drawing();
            drawing.type = type;
            drawing.closePath = closed;
            drawing.hasCurve = hasCurve;
            if (type == PaintType.FILL || type == PaintType.FILL_STROKE) {
                drawing.fillColor = currentFillColor();
            }
            Rectangle2D bounds = path.getBounds2D();
            if (!bounds.isEmpty()) {
                Rect rect = new Rect();
                rect.x0 = (float) bounds.getMinX();
                rect.y0 = (float) bounds.getMinY();
                rect.x1 = (float) bounds.getMaxX();
                rect.y1 = (float) bounds.getMaxY();
                drawing.rect = rect;
            }
            drawing.subpathRects = computeSubpathRects(path);
            drawings.add(drawing);
            resetPath();
        }

        /**
         * Returns the colour the current path is filled with, as {@code 0xRRGGBB}, or
         * {@code null} when it cannot be determined.
         *
         * <p>The graphics state holds the colour that is active while the path is
         * painted, so it is read at the moment the path is recorded. Pattern and
         * shading fills have no colour of their own and are reported as unknown.</p>
         */
        private Integer currentFillColor() {
            try {
                PDGraphicsState state = getGraphicsState();
                if (state == null) {
                    return null;
                }
                PDColor color = state.getNonStrokingColor();
                if (color == null || color.isPattern()) {
                    return null;
                }
                float[] components = color.getComponents();
                PDColorSpace space = color.getColorSpace();
                if (components != null && space instanceof PDDeviceRGB && components.length >= 3) {
                    return rgb(components[0], components[1], components[2]);
                }
                if (components != null && space instanceof PDDeviceGray && components.length >= 1) {
                    return rgb(components[0], components[0], components[0]);
                }
                if (components != null && space instanceof PDDeviceCMYK && components.length >= 4) {
                    float c = components[0];
                    float m = components[1];
                    float y = components[2];
                    float k = components[3];
                    return rgb((1.0f - c) * (1.0f - k),
                            (1.0f - m) * (1.0f - k),
                            (1.0f - y) * (1.0f - k));
                }
                // ICC-based and other exotic spaces: let PDFBox convert them, but only
                // once per path and never fail the collection over it.
                return color.toRGB() & 0xFFFFFF;
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }

        /** Packs three 0..1 channels into {@code 0xRRGGBB}. */
        private static int rgb(float red, float green, float blue) {
            int r = clampChannel(red);
            int g = clampChannel(green);
            int b = clampChannel(blue);
            return (r << 16) | (g << 8) | b;
        }

        /** Converts a 0..1 channel into 0..255. */
        private static int clampChannel(float value) {
            int channel = Math.round(value * 255.0f);
            if (channel < 0) {
                return 0;
            }
            return Math.min(channel, 255);
        }

        /**
         * Splits a path into the bounding boxes of its subpaths. Card diagrams draw every
         * rounded rectangle as one subpath of a single path, so only this split yields
         * usable node boxes.
         */
        private static List<Rect> computeSubpathRects(GeneralPath path) {
            List<Rect> rects = new ArrayList<>();
            java.awt.geom.PathIterator iterator = path.getPathIterator(null);
            double[] coords = new double[6];
            double minX = 0;
            double minY = 0;
            double maxX = 0;
            double maxY = 0;
            boolean started = false;
            while (!iterator.isDone()) {
                int type = iterator.currentSegment(coords);
                if (type == java.awt.geom.PathIterator.SEG_MOVETO) {
                    if (started) {
                        addRect(rects, minX, minY, maxX, maxY);
                    }
                    minX = maxX = coords[0];
                    minY = maxY = coords[1];
                    started = true;
                } else if (type == java.awt.geom.PathIterator.SEG_LINETO
                        || type == java.awt.geom.PathIterator.SEG_QUADTO
                        || type == java.awt.geom.PathIterator.SEG_CUBICTO) {
                    if (!started) {
                        minX = maxX = coords[0];
                        minY = maxY = coords[1];
                        started = true;
                    }
                    minX = Math.min(minX, coords[0]);
                    minY = Math.min(minY, coords[1]);
                    maxX = Math.max(maxX, coords[0]);
                    maxY = Math.max(maxY, coords[1]);
                    if (type == java.awt.geom.PathIterator.SEG_QUADTO
                            || type == java.awt.geom.PathIterator.SEG_CUBICTO) {
                        minX = Math.min(minX, coords[2]);
                        minY = Math.min(minY, coords[3]);
                        maxX = Math.max(maxX, coords[2]);
                        maxY = Math.max(maxY, coords[3]);
                    }
                    if (type == java.awt.geom.PathIterator.SEG_CUBICTO) {
                        minX = Math.min(minX, coords[4]);
                        minY = Math.min(minY, coords[5]);
                        maxX = Math.max(maxX, coords[4]);
                        maxY = Math.max(maxY, coords[5]);
                    }
                } else if (type == java.awt.geom.PathIterator.SEG_CLOSE) {
                    if (started) {
                        addRect(rects, minX, minY, maxX, maxY);
                        started = false;
                    }
                }
                iterator.next();
            }
            if (started) {
                addRect(rects, minX, minY, maxX, maxY);
            }
            return rects;
        }

        private static void addRect(List<Rect> rects, double minX, double minY, double maxX, double maxY) {
            if (maxX <= minX || maxY <= minY) {
                return;
            }
            Rect rect = new Rect();
            rect.x0 = (float) minX;
            rect.y0 = (float) minY;
            rect.x1 = (float) maxX;
            rect.y1 = (float) maxY;
            rects.add(rect);
        }

        private void resetPath() {
            path.reset();
            closed = false;
            hasCurve = false;
        }
    }
}
