package com.notebookpaper.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.SparseArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Generates a realistic B5 lined notebook paper bitmap using Android Canvas.
 * Fully Android-compatible (no java.awt dependency).
 * <p>
 * Default generation produces paper with two ring-binder holes ("buckles").
 * Use {@link #generate(Context, int, int, int)} to request a different number of holes.
 */
public final class NotebookPaperGenerator {

    // B5 dimensions in mm: 176 x 250
    public static final float B5_WIDTH_MM = 176.0f;
    public static final float B5_HEIGHT_MM = 250.0f;

    // Cached texture tile. The tile is deterministic (fixed seed), so one
    // shared instance is safe to reuse across canvases; it is never recycled.
    private static Bitmap sTextureTile;

    // Bounded cache for line-wrapping results. Wrapping is a pure function of
    // (text, maxWidth, textSize) and is recomputed redundantly by drawTypedLines,
    // renderedSpans, drawTextCursor and cursorPosition for the same text, so
    // memoizing it is an output-identical win (every re-wrap becomes a cache hit).
    private static final int MAX_WRAP_CACHE = 512;
    private static final LinkedHashMap<String, List<String>> sWrapCache =
            new LinkedHashMap<String, List<String>>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, List<String>> eldest) {
            return size() > MAX_WRAP_CACHE;
        }
    };

    // Notebook measurements in mm (relative to the B5 page)
    public static final float TOP_MARGIN_MM = 25.0f;
    public static final float HEADER_GAP_MM = 4.0f;
    public static final float LINE_SPACING_MM = 8.0f;
    public static final float LEFT_MARGIN_MM = 20.0f;
    private static final float HOLE_X_MM = 8.0f;
    private static final float HOLE_RADIUS_MM = 3.0f;
    private static final float FIRST_HOLE_Y_MM = 30.0f;
    private static final float LAST_HOLE_Y_MM = 220.0f;

    // Default number of ring-binder holes ("buckles")
    public static final int DEFAULT_BUCKLE_COUNT = 2;

    /**
     * Horizontal text position relative to the red margin line.
     */
    public enum HorizontalPosition {
        LEFT_OF_MARGIN,
        RIGHT_OF_MARGIN,
        SPAN_FULL
    }

    /**
     * A single line of typed text on the notebook paper.
     */
    public static final class TypedLine {
        public final int lineIndex;
        public final String text;
        public final HorizontalPosition position;
        public final float startXMm;

        public TypedLine(int lineIndex, String text) {
            this(lineIndex, text, HorizontalPosition.RIGHT_OF_MARGIN, Float.NaN);
        }

        public TypedLine(int lineIndex, String text, HorizontalPosition position) {
            this(lineIndex, text, position, Float.NaN);
        }

        public TypedLine(int lineIndex, String text, HorizontalPosition position, float startXMm) {
            this.lineIndex = lineIndex;
            this.text = text;
            this.position = position;
            this.startXMm = startXMm;
        }

        public static TypedLine leftOfMargin(int lineIndex, String text) {
            return new TypedLine(lineIndex, text, HorizontalPosition.LEFT_OF_MARGIN);
        }

        public static TypedLine rightOfMargin(int lineIndex, String text) {
            return new TypedLine(lineIndex, text, HorizontalPosition.RIGHT_OF_MARGIN);
        }

        public static TypedLine spanFull(int lineIndex, String text) {
            return new TypedLine(lineIndex, text, HorizontalPosition.SPAN_FULL);
        }
    }

    /**
     * Shared layout result for a single typed line.
     * All rendering functions (text, cursor, highlight, touch mapping)
     * use this so they always agree on positions.
     */
    public static final class LineLayout {
        public final int lineIndex;
        public final int firstVisualLine;
        public final int wrappedCount;
        public final float startX;
        public final List<String> segments;
        public final List<Float> segmentX;
        public final float widthPx;

        // Cursor info (only populated for the cursor line)
        public int cursorSegment = -1;
        public int cursorOffsetInSegment = 0;
        public float cursorX = 0;

        LineLayout(int lineIndex, int firstVisualLine, int wrappedCount, float startX,
                List<String> segments, List<Float> segmentX, float widthPx) {
            this.lineIndex = lineIndex;
            this.firstVisualLine = firstVisualLine;
            this.wrappedCount = wrappedCount;
            this.startX = startX;
            this.segments = segments;
            this.segmentX = segmentX;
            this.widthPx = widthPx;
        }
    }

    /**
     * Top margin in pixels for a bitmap of the given height.
     */
    public static int topMarginPx(int heightPx) {
        return Math.round(TOP_MARGIN_MM * (heightPx / B5_HEIGHT_MM));
    }

    /**
     * Ruled line spacing in pixels for a bitmap of the given height.
     */
    public static int lineSpacingPx(int heightPx) {
        return Math.round(LINE_SPACING_MM * (heightPx / B5_HEIGHT_MM));
    }

    /**
     * Left margin line position in pixels for a bitmap of the given width.
     */
    public static int marginLeftPx(int widthPx) {
        return Math.round(LEFT_MARGIN_MM * (widthPx / B5_WIDTH_MM));
    }

    /**
     * Computes the shared layout for all typed lines in a single pass.
     * This is the single source of truth for text, cursor, highlight,
     * and touch-to-line mapping. All callers must use this result so
     * their positions agree.
     *
     * @param textPaint          paint configured with the correct text size/typeface
     * @param typedLines         text to draw (null or empty for none)
     * @param topMarginPx        top margin in pixels
     * @param lineSpacingPx      ruled line spacing in pixels
     * @param widthPx            bitmap width in pixels
     * @param cursorLineIndex    line index of the active cursor (-1 for none)
     * @param cursorOffsetClusters grapheme-cluster offset of the cursor (-1 for none)
     * @return per-line layout results, sorted by line index
     */
    static List<LineLayout> computeLayouts(Paint textPaint, List<TypedLine> typedLines,
            int topMarginPx, int lineSpacingPx, float widthPx,
            int cursorLineIndex, int cursorOffsetClusters) {
        List<LineLayout> layouts = new ArrayList<>();
        if (typedLines == null || typedLines.isEmpty()) return layouts;

        float rightPad = 6f * (widthPx / B5_WIDTH_MM);
        List<TypedLine> ordered = new ArrayList<>(typedLines);
        Collections.sort(ordered, (l1, l2) -> Integer.compare(l1.lineIndex, l2.lineIndex));
        int nextFreeLine = 0;

        for (TypedLine tl : ordered) {
            if (tl.text == null || tl.text.isEmpty()) {
                layouts.add(new LineLayout(tl.lineIndex, nextFreeLine, 0,
                        textStartX(tl.position, widthPx, widthPx / B5_WIDTH_MM),
                        Collections.emptyList(), Collections.emptyList(), widthPx));
                continue;
            }

            float sx = widthPx / B5_WIDTH_MM;
            float startX;
            if (!Float.isNaN(tl.startXMm)) {
                startX = Math.max(3f * sx, Math.min(tl.startXMm * sx, widthPx));
            } else {
                startX = textStartX(tl.position, widthPx, sx);
            }
            float available = (tl.position == HorizontalPosition.SPAN_FULL)
                    ? widthPx - 2f * rightPad
                    : widthPx - startX - rightPad;

            List<String> wrapped = wrapLines(textPaint, tl.text, Math.max(available, 1f));
            int firstLine = Math.max(tl.lineIndex, nextFreeLine);

            // Compute segment X positions with deterministic jitter that
            // matches drawHandwrittenText exactly.
            List<Float> segmentX = new ArrayList<>(wrapped.size());
            Random rnd = new Random(42 + tl.lineIndex * 7919);
            float charX = startX;
            for (int s = 0; s < wrapped.size(); s++) {
                segmentX.add(charX);
                String seg = wrapped.get(s);
                List<String> clusters = MyanmarSupport.graphemeClusters(seg);
                for (String cluster : clusters) {
                    if (cluster.trim().isEmpty()) {
                        charX += textPaint.measureText(cluster);
                        continue;
                    }
                    charX += textPaint.measureText(cluster)
                            + (rnd.nextFloat() - 0.5f) * 0.5f * sx;
                }
            }

            LineLayout layout = new LineLayout(tl.lineIndex, firstLine, wrapped.size(),
                    startX, wrapped, segmentX, widthPx);

            // Cursor info for the cursor line
            if (tl.lineIndex == cursorLineIndex && cursorOffsetClusters >= 0) {
                int[] pos = cursorPositionClusters(wrapped, cursorOffsetClusters);
                if (pos[0] >= 0 && pos[0] < wrapped.size()) {
                    layout.cursorSegment = pos[0];
                    layout.cursorOffsetInSegment = pos[1];
                    String segment = wrapped.get(pos[0]);
                    layout.cursorX = segmentX.get(pos[0])
                            + measureClusterPrefixWithJitter(
                                    textPaint, segment, pos[1],
                                    42 + tl.lineIndex * 7919, sx);
                }
            }

            layouts.add(layout);
            nextFreeLine = firstLine + wrapped.size();
        }

        return layouts;
    }

    /**
     * Cursor position using grapheme-cluster offsets instead of codepoint
     * offsets. Returns {segmentIndex, clusterOffsetWithinSegment}.
     */
    static int[] cursorPositionClusters(List<String> segments, int cursorClusterOffset) {
        if (segments == null || segments.isEmpty() || cursorClusterOffset < 0)
            return new int[] { -1, -1 };
        int cum = 0;
        for (int s = 0; s < segments.size(); s++) {
            String seg = segments.get(s);
            List<String> clusters = MyanmarSupport.graphemeClusters(seg);
            int seglen = clusters.size();
            if (cursorClusterOffset <= cum + seglen) {
                return new int[] { s, cursorClusterOffset - cum };
            }
            cum += seglen;
        }
        String lastSeg = segments.get(segments.size() - 1);
        int lastLen = MyanmarSupport.graphemeClusters(lastSeg).size();
        return new int[] { segments.size() - 1, lastLen };
    }

    /**
     * Measures the jittered advance of the first n grapheme clusters of a
     * segment, using the same jitter logic as drawHandwrittenText. This
     * guarantees the cursor lands at the same x as the drawn text.
     */
    static float measureClusterPrefixWithJitter(Paint textPaint, String segment,
            int nClusters, long seed, float sx) {
        if (nClusters <= 0) return 0f;
        List<String> clusters = MyanmarSupport.graphemeClusters(segment);
        if (clusters.isEmpty()) return 0f;
        nClusters = Math.min(nClusters, clusters.size());
        Random rnd = new Random(seed);
        float x = 0f;
        for (int i = 0; i < nClusters; i++) {
            String cluster = clusters.get(i);
            if (cluster.trim().isEmpty()) {
                x += textPaint.measureText(cluster);
                continue;
            }
            x += textPaint.measureText(cluster);
            x += (rnd.nextFloat() - 0.5f) * 0.5f * sx;
        }
        return x;
    }

    /**
     * Generates the notebook paper bitmap with the default number of buckles.
     */
    public static Bitmap generate(Context context, int widthPx, int heightPx) {
        return generate(context, widthPx, heightPx, DEFAULT_BUCKLE_COUNT);
    }

    /**
     * Generates the notebook paper bitmap.
     */
    public static Bitmap generate(Context context, int widthPx, int heightPx, int buckleCount) {
        return generate(context, widthPx, heightPx, buckleCount, (List<TypedLine>) null);
    }

    /**
     * Generates the blank paper background (base color, texture, vignette,
     * ruled lines, header/margin lines, and binding holes) with no text.
     */
    public static Bitmap generateBlankPaper(int widthPx, int heightPx, int buckleCount) {
        Bitmap bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint();
        paint.setAntiAlias(true);

        float sx = widthPx / B5_WIDTH_MM;
        float sy = heightPx / B5_HEIGHT_MM;

        drawPaperBase(canvas, paint, widthPx, heightPx);
        drawPaperTexture(canvas, paint, widthPx, heightPx);
        drawVignette(canvas, paint, widthPx, heightPx);

        int topMarginPx = Math.round(TOP_MARGIN_MM * sy);
        int lineSpacingPx = Math.round(LINE_SPACING_MM * sy);

        drawRuledLines(canvas, paint, widthPx, heightPx, topMarginPx, lineSpacingPx);
        drawHeaderLine(canvas, paint, widthPx, topMarginPx, sy);
        drawMarginLine(canvas, paint, heightPx, sx);
        drawBindingHoles(canvas, paint, widthPx, heightPx, buckleCount);

        return bitmap;
    }

    /**
     * Draws typed lines onto an already-rendered blank paper bitmap.
     */
    public static void drawTextOnPaper(Canvas canvas, Paint paint, Context context, int w, int h,
                                        int topMarginPx, int lineSpacingPx, float sx, float sy,
                                        List<TypedLine> typedLines, int cursorLineIndex,
                                        int cursorOffsetClusters) {
        if (typedLines == null || typedLines.isEmpty()) return;
        drawTypedLines(canvas, paint, context, w, h, topMarginPx, lineSpacingPx, sx, sy, typedLines,
                cursorLineIndex, cursorOffsetClusters);
    }

    /**
     * Generates the notebook paper bitmap with typed lines.
     */
    public static Bitmap generate(Context context, int widthPx, int heightPx, int buckleCount, List<TypedLine> typedLines) {
        Bitmap bitmap = generateBlankPaper(widthPx, heightPx, buckleCount);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint();
        paint.setAntiAlias(true);

        float sx = widthPx / B5_WIDTH_MM;
        float sy = heightPx / B5_HEIGHT_MM;
        int topMarginPx = Math.round(TOP_MARGIN_MM * sy);
        int lineSpacingPx = Math.round(LINE_SPACING_MM * sy);

        if (typedLines != null && !typedLines.isEmpty()) {
            drawTypedLines(canvas, paint, context, widthPx, heightPx, topMarginPx, lineSpacingPx, sx, sy, typedLines,
                    -1, -1, false);
        }

        return bitmap;
    }

    /**
     * Legacy API using SparseArray (line index -> text).
     * Text is positioned RIGHT_OF_MARGIN by default.
     */
    public static Bitmap generate(Context context, int widthPx, int heightPx, int buckleCount, SparseArray<String> lines) {
        if (lines == null || lines.size() == 0) return generate(context, widthPx, heightPx, buckleCount);
        List<TypedLine> typedLines = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            typedLines.add(new TypedLine(lines.keyAt(i), lines.valueAt(i)));
        }
        return generate(context, widthPx, heightPx, buckleCount, typedLines);
    }

    /**
     * Legacy convenience: renders text starting at ruled line 0, one line per array entry.
     */
    public static Bitmap generate(Context context, int widthPx, int heightPx, int buckleCount, String[] lines) {
        if (lines == null || lines.length == 0) return generate(context, widthPx, heightPx, buckleCount);
        List<TypedLine> typedLines = new ArrayList<>(lines.length);
        for (int i = 0; i < lines.length; i++) {
            typedLines.add(new TypedLine(i, lines[i]));
        }
        return generate(context, widthPx, heightPx, buckleCount, typedLines);
    }

    private static void drawPaperBase(Canvas canvas, Paint paint, int w, int h) {
        paint.setColor(Color.argb(255, 244, 241, 234));
        canvas.drawRect(0, 0, w, h, paint);
    }

    private static void drawPaperTexture(Canvas canvas, Paint paint, int w, int h) {
        int tileSize = 128;
        Bitmap tile = createTextureTile(tileSize);
        android.graphics.Rect src = new android.graphics.Rect();
        android.graphics.RectF dst = new android.graphics.RectF();
        for (int y = 0; y < h; y += tileSize) {
            for (int x = 0; x < w; x += tileSize) {
                int tw = Math.min(tileSize, w - x);
                int th = Math.min(tileSize, h - y);
                src.set(0, 0, tw, th);
                dst.set(x, y, x + tw, y + th);
                canvas.drawBitmap(tile, src, dst, paint);
            }
        }
    }

    private static Bitmap createTextureTile(int size) {
        if (sTextureTile != null && sTextureTile.getWidth() == size
                && sTextureTile.getHeight() == size && !sTextureTile.isRecycled()) {
            return sTextureTile;
        }
        Bitmap tile = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(tile);
        Paint p = new Paint();
        Random rnd = new Random(42);
        int grainCount = size * size / 8;
        for (int i = 0; i < grainCount; i++) {
            int x = rnd.nextInt(size);
            int y = rnd.nextInt(size);
            int shade = rnd.nextInt(12);
            p.setColor(Color.argb(rnd.nextInt(40) + 10, shade, shade, shade));
            c.drawPoint(x, y, p);
        }
        sTextureTile = tile;
        return tile;
    }

    private static void drawVignette(Canvas canvas, Paint paint, int w, int h) {
        RadialGradient vignette = new RadialGradient(
                w / 2f, h / 2f, Math.max(w, h) / 1.3f,
                new int[]{Color.argb(0, 0, 0, 0), Color.argb(20, 0, 0, 0), Color.argb(55, 0, 0, 0)},
                new float[]{0f, 0.7f, 1f},
                Shader.TileMode.CLAMP);
        paint.setShader(vignette);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(null);
    }

    private static void drawRuledLines(Canvas canvas, Paint paint, int w, int h, int topMarginPx, int lineSpacingPx) {
        Random rnd = new Random(42);
        int lineCount = h / lineSpacingPx;

        paint.setColor(Color.argb(150, 150, 160, 220));
        paint.setStrokeWidth(2.5f);
        for (int i = 0; i < lineCount; i++) {
            float y = topMarginPx + i * lineSpacingPx + (rnd.nextInt(3) - 1);
            canvas.drawLine(0, y, w, y, paint);
        }
        paint.setColor(Color.argb(200, 90, 105, 175));
        paint.setStrokeWidth(1.0f);
        for (int i = 0; i < lineCount; i++) {
            float y = topMarginPx + i * lineSpacingPx + (rnd.nextInt(3) - 1);
            canvas.drawLine(0, y, w, y, paint);
        }
    }

    private static void drawHeaderLine(Canvas canvas, Paint paint, int w, int topMarginPx, float sy) {
        int headerLineY = topMarginPx - Math.round(HEADER_GAP_MM * sy);
        paint.setColor(Color.argb(180, 150, 150, 165));
        paint.setStrokeWidth(2.0f);
        canvas.drawLine(0, headerLineY, w, headerLineY, paint);
    }

    private static void drawMarginLine(Canvas canvas, Paint paint, int h, float sx) {
        int marginLeftPx = Math.round(LEFT_MARGIN_MM * sx);
        paint.setColor(Color.argb(170, 210, 90, 85));
        paint.setStrokeWidth(3.0f);
        canvas.drawLine(marginLeftPx, 0, marginLeftPx, h, paint);
        paint.setColor(Color.argb(220, 180, 55, 50));
        paint.setStrokeWidth(1.0f);
        canvas.drawLine(marginLeftPx, 0, marginLeftPx, h, paint);
    }

    /**
     * Draws typed lines onto the paper canvas using the shared layout computation.
     * Text, cursor, and highlight all use LineLayout from computeLayouts() so
     * their positions always agree.
     */
    private static void drawTypedLines(Canvas canvas, Paint paint, Context context, int w, int h,
                                        int topMarginPx, int lineSpacingPx, float sx, float sy,
                                        List<TypedLine> typedLines, int cursorLineIndex,
                                        int cursorOffset, int cursorOffsetClusters) {
        Paint textPaint = new Paint();
        textPaint.setAntiAlias(true);
        textPaint.setSubpixelText(true);
        textPaint.setColor(Color.argb(220, 40, 40, 60));
        textPaint.setTextSize(lineSpacingPx * 0.6f);
        textPaint.setTypeface(MyanmarSupport.resolveTypeface(context));

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        int descent = (int) Math.ceil(fm.descent);
        float ascent = fm.ascent;

        List<LineLayout> layouts = computeLayouts(textPaint, typedLines,
                topMarginPx, lineSpacingPx, w, cursorLineIndex, cursorOffsetClusters);

        // Draw highlight for the active line, based on its visual line index
        // from the shared layout (not mEditingLineIndex * lineSpacingPx).
        for (LineLayout layout : layouts) {
            if (layout.cursorSegment >= 0) {
                float highlightY = topMarginPx + layout.firstVisualLine * lineSpacingPx;
                float highlightX = layout.startX;
                float highlightW = w - layout.startX;
                paint.setColor(Color.argb(70, 30, 130, 210));
                canvas.drawRect(highlightX, highlightY,
                        highlightX + highlightW, highlightY + lineSpacingPx, paint);
                break;
            }
        }

        for (LineLayout layout : layouts) {
            if (layout.segments.isEmpty()) continue;

            for (int s = 0; s < layout.segments.size(); s++) {
                String segment = layout.segments.get(s);
                float lineY = topMarginPx + (layout.firstVisualLine + s) * lineSpacingPx;
                if (lineY > h) break;
                float baselineY = lineY - descent * 0.6f;
                float x = layout.segmentX.get(s);

                drawHandwrittenText(canvas, textPaint, segment, x, baselineY,
                        42 + layout.lineIndex * 7919, sx, sy);

                if (layout.cursorSegment >= 0 && s == layout.cursorSegment) {
                    drawTextCursorAt(canvas, textPaint, layout, s, baselineY, ascent, descent,
                            42 + layout.lineIndex * 7919, sx);
                }
            }
        }
    }

    /**
     * Draws the cursor at the pre-computed layout position. Uses the same
     * jittered cluster measurement as drawHandwrittenText so the cursor
     * aligns exactly with the drawn text.
     */
    private static void drawTextCursorAt(Canvas canvas, Paint textPaint, LineLayout layout,
            int segmentIndex, float baselineY, float ascent, int descent,
            long seed, float sx) {
        Paint cursorPaint = new Paint();
        cursorPaint.setColor(Color.argb(255, 30, 130, 210));
        float cursorX = layout.cursorX;
        float cursorWidth = 2f * sx;
        canvas.drawRect(cursorX, baselineY + ascent,
                cursorX + cursorWidth, baselineY + descent, cursorPaint);
    }

    public static final class RenderedSpan {
        public final int lineIndex;
        public final int firstLine;
        public final int lineCount;

        public RenderedSpan(int lineIndex, int firstLine, int lineCount) {
            this.lineIndex = lineIndex;
            this.firstLine = firstLine;
            this.lineCount = lineCount;
        }
    }

    public static List<RenderedSpan> renderedSpans(Context context, List<TypedLine> typedLines,
            int w, int h, int topMarginPx, int lineSpacingPx, float sx, float sy) {
        Paint textPaint = new Paint();
        textPaint.setAntiAlias(true);
        textPaint.setSubpixelText(true);
        textPaint.setColor(Color.argb(220, 40, 40, 60));
        textPaint.setTextSize(lineSpacingPx * 0.6f);
        textPaint.setTypeface(MyanmarSupport.resolveTypeface(context));

        List<LineLayout> layouts = computeLayouts(textPaint, typedLines,
                topMarginPx, lineSpacingPx, w, -1, -1);

        List<RenderedSpan> spans = new ArrayList<>();
        for (LineLayout layout : layouts) {
            if (layout.wrappedCount == 0) continue;
            spans.add(new RenderedSpan(layout.lineIndex, layout.firstVisualLine, layout.wrappedCount));
        }
        return spans;
    }

    /**
     * Legacy cursor position using codepoint offsets. Kept for compatibility;
     * new code should use computeLayouts() which provides cluster-aware cursor
     * positioning.
     */
    static int[] cursorPosition(Paint textPaint, String text, float available, int cursorOffset) {
        if (text == null || text.isEmpty() || cursorOffset < 0) return new int[] { -1, -1 };
        float maxWidth = Math.max(available, 1f);
        String[] parts = text.split("\n", -1);
        int remaining = cursorOffset;
        int visualLine = 0;
        int lastSegmentLine = -1;
        int lastSegmentOffset = 0;
        for (int p = 0; p < parts.length; p++) {
            String part = parts[p];
            List<String> wrapped = wrapLines(textPaint, part, maxWidth);
            if (wrapped.isEmpty()) wrapped.add("");
            int partLen = part.length();
            if (remaining <= partLen) {
                int cum = 0;
                for (int s = 0; s < wrapped.size(); s++) {
                    String seg = wrapped.get(s);
                    int seglen = seg.length();
                    if (remaining <= cum + seglen) {
                        return new int[] { visualLine + s, remaining - cum };
                    }
                    cum += seglen;
                }
                String lastSeg = wrapped.get(wrapped.size() - 1);
                return new int[] { visualLine + wrapped.size() - 1, lastSeg.length() };
            }
            remaining -= partLen + 1;
            visualLine += wrapped.size();
            lastSegmentLine = visualLine - 1;
            lastSegmentOffset = wrapped.get(wrapped.size() - 1).length();
        }
        return new int[] { lastSegmentLine, lastSegmentOffset };
    }

    public static void drawTextCursor(Canvas canvas, Paint textPaint, Context context, int w, int h,
            int topMarginPx, int lineSpacingPx, float sx, float sy,
            List<TypedLine> lines, int cursorLineIndex, int cursorOffset) {
        if (lines == null || lines.isEmpty() || cursorLineIndex < 0 || cursorOffset < 0) return;
        textPaint.setAntiAlias(true);
        textPaint.setSubpixelText(true);
        textPaint.setColor(Color.argb(220, 40, 40, 60));
        textPaint.setTextSize(lineSpacingPx * 0.6f);
        textPaint.setTypeface(MyanmarSupport.resolveTypeface(context));
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float ascent = fm.ascent;
        int descent = (int) Math.ceil(fm.descent);

        // Convert codepoint offset to cluster offset for the cursor line
        TypedLine cursorLine = null;
        for (TypedLine tl : lines) {
            if (tl.lineIndex == cursorLineIndex) {
                cursorLine = tl;
                break;
            }
        }
        if (cursorLine == null || cursorLine.text == null) return;

        int cursorOffsetClusters = codepointOffsetToClusterOffset(cursorLine.text, cursorOffset);

        List<LineLayout> layouts = computeLayouts(textPaint, lines,
                topMarginPx, lineSpacingPx, w, cursorLineIndex, cursorOffsetClusters);

        for (LineLayout layout : layouts) {
            if (layout.cursorSegment < 0) continue;
            String segment = layout.segments.get(layout.cursorSegment);
            float lineY = topMarginPx + (layout.firstVisualLine + layout.cursorSegment) * lineSpacingPx;
            float baselineY = lineY - descent * 0.6f;
            Paint cursorPaint = new Paint();
            cursorPaint.setColor(Color.argb(255, 30, 130, 210));
            float cursorWidth = 2f * sx;
            canvas.drawRect(layout.cursorX, baselineY + ascent,
                    layout.cursorX + cursorWidth, baselineY + descent, cursorPaint);
            return;
        }
    }

    /**
     * Converts a UTF-16 codepoint offset into a grapheme-cluster offset for
     * the given text, so Myanmar combining stacks stay whole.
     */
    public static int codepointOffsetToClusterOffset(String text, int codepointOffset) {
        if (text == null || codepointOffset <= 0) return 0;
        List<String> clusters = MyanmarSupport.graphemeClusters(text);
        int codepointCum = 0;
        for (int i = 0; i < clusters.size(); i++) {
            String cluster = clusters.get(i);
            int clusterLen = cluster.length();
            if (codepointOffset <= codepointCum + clusterLen) {
                return i;
            }
            codepointCum += clusterLen;
        }
        return clusters.size();
    }

    /** Left edge of text for non-centered positions. */
    private static float textStartX(HorizontalPosition position, int w, float sx) {
        if (position == HorizontalPosition.LEFT_OF_MARGIN) return 3f * sx;
        return Math.round(LEFT_MARGIN_MM * sx) + 4f * sx; // RIGHT_OF_MARGIN (default)
    }

    private static List<String> wrapLines(Paint paint, String text, float maxWidth) {
        String key = wrapKey(text, maxWidth, paint.getTextSize());
        synchronized (sWrapCache) {
            List<String> cached = sWrapCache.get(key);
            if (cached != null) return cached;
        }
        List<String> result = computeWrapLines(paint, text, maxWidth);
        synchronized (sWrapCache) {
            sWrapCache.put(key, result);
        }
        return result;
    }

    private static String wrapKey(String text, float maxWidth, float textSize) {
        return text + "\u001F" + Float.floatToRawIntBits(maxWidth) + "\u001F"
                + Double.doubleToRawLongBits(textSize);
    }

    private static List<String> computeWrapLines(Paint paint, String text, float maxWidth) {
        List<String> lines = new ArrayList<>();
        String[] segments = text.split("\n", -1);
        for (String segment : segments) {
            if (segment.isEmpty()) {
                lines.add("");
                continue;
            }
            List<String> clusters = MyanmarSupport.graphemeClusters(segment);
            float[] widths = new float[clusters.size()];
            for (int i = 0; i < widths.length; i++) {
                widths[i] = paint.measureText(clusters.get(i));
            }
            lines.addAll(wrapClusters(clusters, widths, maxWidth));
        }
        return lines;
    }

    /**
     * Greedy line wrapping over grapheme clusters. Lines break only where
     * {@link #breakAllowedBefore} says so (after a space, or between Myanmar
     * syllables). A single word wider than the page is hard-broken at a cluster
     * boundary as a last resort. Spaces never start a wrapped line and hang
     * past the margin instead of forcing a break.
     */
    static List<String> wrapClusters(List<String> clusters, float[] widths, float maxWidth) {
        List<String> lines = new ArrayList<>();
        int n = clusters.size();
        int start = 0;
        while (start < n) {
            if (!lines.isEmpty()) {
                while (start < n && isBlank(clusters.get(start))) start++;
            }
            if (start >= n) break;

            float width = 0f;
            int lastBreak = -1;
            int i = start;
            int end = n;
            for (; i < n; i++) {
                if (i > start && breakAllowedBefore(clusters.get(i - 1), clusters.get(i))) {
                    lastBreak = i;
                }
                if (i > start && !isBlank(clusters.get(i)) && width + widths[i] > maxWidth) {
                    end = lastBreak > start ? lastBreak : i;
                    break;
                }
                width += widths[i];
            }

            int last = end;
            while (last > start && isBlank(clusters.get(last - 1))) last--;
            StringBuilder line = new StringBuilder();
            for (int k = start; k < last; k++) line.append(clusters.get(k));
            lines.add(line.toString());
            start = end;
        }
        return lines;
    }

    private static boolean isBlank(String s) {
        return s.trim().isEmpty();
    }

    private static boolean isMyanmarCp(int cp) {
        return cp >= 0x1000 && cp <= 0x109F;
    }

    /**
     * Whether a line may break between two adjacent clusters. Latin text breaks
     * only after a space. Myanmar breaks between syllables, but never before a
     * final consonant (a cluster carrying asat U+103A) or before the section
     * marks U+104A/U+104B.
     */
    private static boolean breakAllowedBefore(String prev, String cur) {
        if (isBlank(prev)) return true;
        if (isBlank(cur)) return false;
        int p = prev.codePointAt(0);
        int c = cur.codePointAt(0);
        if (!isMyanmarCp(p) || !isMyanmarCp(c)) return false;
        if (c == 0x104A || c == 0x104B) return false;
        return cur.indexOf('\u103A') < 0;
    }

    private static void drawHandwrittenText(Canvas canvas, Paint textPaint, String text, float x, float baselineY, long seed, float sx, float sy) {
        List<String> clusters = MyanmarSupport.graphemeClusters(text);
        float charX = x;
        Random rnd = new Random(seed);

        for (String cluster : clusters) {
            if (cluster.isEmpty()) continue;

            boolean isSpace = cluster.trim().isEmpty();
            if (isSpace) {
                charX += textPaint.measureText(cluster);
                continue;
            }

            float jitterX = (rnd.nextFloat() - 0.5f) * 0.3f * sx;
            float jitterY = (rnd.nextFloat() - 0.5f) * 0.2f * sy;
            float rotation = (rnd.nextFloat() - 0.5f) * 0.005f;

            int alphaVariation = rnd.nextInt(30) - 15;
            int alpha = Math.max(160, Math.min(240, 210 + alphaVariation));
            textPaint.setAlpha(alpha);

            canvas.save();
            canvas.translate(charX + jitterX, baselineY + jitterY);
            canvas.rotate(rotation * 57.29578f);
            canvas.drawText(cluster, 0, 0, textPaint);
            canvas.restore();

            charX += textPaint.measureText(cluster) + (rnd.nextFloat() - 0.5f) * 0.5f * sx;
        }
        textPaint.setAlpha(255);
    }

    private static void drawBindingHoles(Canvas canvas, Paint paint, int w, int h, int buckleCount) {
        int holeX = Math.round(HOLE_X_MM * (w / B5_WIDTH_MM));
        int holeRadius = Math.round(HOLE_RADIUS_MM * (w / B5_WIDTH_MM));
        int firstHoleY = Math.round(FIRST_HOLE_Y_MM * (h / B5_HEIGHT_MM));
        int lastHoleY = Math.round(LAST_HOLE_Y_MM * (h / B5_HEIGHT_MM));
        if (buckleCount <= 1) {
            addBuckle(canvas, paint, holeX, firstHoleY, holeRadius);
        } else {
            float span = lastHoleY - firstHoleY;
            for (int i = 0; i < buckleCount; i++) {
                float fraction = (buckleCount == 1) ? 0f : (i / (float) (buckleCount - 1));
                int holeY = Math.round(firstHoleY + span * fraction);
                addBuckle(canvas, paint, holeX, holeY, holeRadius);
            }
        }
    }

    private static void addBuckle(Canvas canvas, Paint paint, int cx, int cy, int radius) {
        paint.setColor(Color.argb(255, 150, 150, 150));
        canvas.drawCircle(cx, cy, radius, paint);
        paint.setColor(Color.argb(255, 100, 100, 100));
        paint.setStrokeWidth(1.5f);
        canvas.drawCircle(cx, cy, radius, paint);
    }
}
