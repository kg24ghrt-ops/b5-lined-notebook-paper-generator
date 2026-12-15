package com.notebookpaper.android.app;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.SparseArray;
import android.view.MenuItem;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.content.FileProvider;
import com.notebookpaper.android.NotebookPaperGenerator;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    private static final float WORKING_DPI = 150f;
    private static final float SAVE_DPI = 300f;
    private static final float MM_PER_INCH = 25.4f;
    private static final String NOTES_FILE = "notes.txt";

    private static final int EDIT_DEBOUNCE_MS = 200;
    private static final int CURSOR_BLINK_MS = 520;

    private Toolbar mToolbar;
    private ZoomableImageView mPaperImage;
    private EditText mLineEdit;
    private View mEditorCard;
    private ProgressBar mProgressBar;
    private Button mSaveButton;
    private Button mShareButton;

    private final SparseArray<String> mLineTexts = new SparseArray<>();
    private final SparseArray<NotebookPaperGenerator.HorizontalPosition> mLinePositions =
            new SparseArray<>();
    private final SparseArray<Float> mLineTapXmm = new SparseArray<>();
    private int mEditingLineIndex = -1;

    // Cached blank paper (base + texture + lines + holes), regenerated only
    // when the working size changes. Text is drawn onto a copy of this.
    private Bitmap mBlankPaper;
    private int mBlankWidth;
    private int mBlankHeight;

    // mCachedTextRender: paper with text, no cursor.
    // mCursorRender:   paper with text AND cursor (built once per text/selection
    // change). The blink handler simply swaps between the two -- no per-blink
    // bitmap copy, no Canvas work, no GC.
    private Bitmap mCachedTextRender;
    private Bitmap mCursorRender;

    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Handler mEditHandler = new Handler(Looper.getMainLooper());
    private final Handler mCursorHandler = new Handler(Looper.getMainLooper());
    private Runnable mDebounceRender;

    private boolean mCursorVisible;
    private final Runnable mCursorBlink = new Runnable() {
        @Override
        public void run() {
            if (mEditingLineIndex < 0) return;
            mCursorVisible = !mCursorVisible;
            mMain.post(() -> applyPaperImage());
            mCursorHandler.postDelayed(this, CURSOR_BLINK_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        mToolbar = findViewById(R.id.toolbar);
        setSupportActionBar(mToolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(false);
        }

        mPaperImage = findViewById(R.id.paperImage);
        mLineEdit = findViewById(R.id.lineEdit);
        mEditorCard = findViewById(R.id.editorCard);
        mProgressBar = findViewById(R.id.progress);
        mSaveButton = findViewById(R.id.saveButton);
        mShareButton = findViewById(R.id.shareButton);

        loadNotes();

        mPaperImage.post(this::generatePaper);

        mPaperImage.setOnLineTapListener((bitmapX, bitmapY) -> onPaperTapped(bitmapX, bitmapY));
        mPaperImage.setOnDoubleTapListener(this::toggleZoom);

        mLineEdit.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    commitEdit();
                    return true;
                }
                return false;
            }
        });

        mLineEdit.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (!hasFocus) commitEdit();
            }
        });

        mLineEdit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (mEditingLineIndex < 0) return;
                String text = s.toString();
                if (TextUtils.isEmpty(text)) {
                    mLineTexts.remove(mEditingLineIndex);
                } else {
                    mLineTexts.put(mEditingLineIndex, text);
                }
                scheduleDebouncedRender();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        mDebounceRender = () -> {
            saveNotes();
            renderPaper();
        };

        mSaveButton.setOnClickListener(v -> saveToGallery());
        mShareButton.setOnClickListener(v -> sharePaper());
    }

    @Override
    public boolean onCreateOptionsMenu(android.view.Menu menu) {
        getMenuInflater().inflate(R.menu.toolbar_menu, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_clear_line) {
            clearLine();
            return true;
        }
        if (id == R.id.action_clear_all) {
            clearAll();
            return true;
        }
        if (id == R.id.action_regenerate) {
            generatePaper();
            Toast.makeText(this, getString(R.string.msg_regenerated), Toast.LENGTH_SHORT).show();
            return true;
        }
        if (id == R.id.action_reset_zoom) {
            mPaperImage.zoomToCenter();
            return true;
        }
        if (id == R.id.action_terms) {
            startActivity(new Intent(this, TermsOfUseActivity.class));
            return true;
        }
        if (id == R.id.action_settings) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void onPaperTapped(float bitmapX, float bitmapY) {
        if (mEditingLineIndex >= 0) {
            commitEdit();
        }
        int height = Math.max(1, mPaperImage.getHeight());
        Bitmap paper = mPaperImage.getPaperBitmap();
        int bmHeight = paper != null ? paper.getHeight() : height;
        int topMargin = NotebookPaperGenerator.topMarginPx(bmHeight);
        int spacing = NotebookPaperGenerator.lineSpacingPx(bmHeight);
        if (bitmapY < topMargin) return;
        int lineIndex = Math.round((bitmapY - topMargin) / (float) spacing);
        if (lineIndex < 0) return;
        int w = paper != null ? paper.getWidth() : Math.max(1, mPaperImage.getWidth());
        float sx = w / (float) NotebookPaperGenerator.B5_WIDTH_MM;
        List<NotebookPaperGenerator.TypedLine> lines = typedLinesCopy();
        List<NotebookPaperGenerator.RenderedSpan> spans = NotebookPaperGenerator.renderedSpans(
                this, lines, w, bmHeight, topMargin, spacing, sx, 1f);
        int tappedLine = lineIndex;
        for (NotebookPaperGenerator.RenderedSpan span : spans) {
            if (tappedLine >= span.firstLine && tappedLine < span.firstLine + span.lineCount) {
                tappedLine = span.lineIndex;
                break;
            }
        }
        lineIndex = tappedLine;

        NotebookPaperGenerator.HorizontalPosition position = mLinePositions.get(lineIndex);
        if (position == null && paper != null) {
            float marginLineX = NotebookPaperGenerator.LEFT_MARGIN_MM * sx;
            position = bitmapX < marginLineX
                    ? NotebookPaperGenerator.HorizontalPosition.LEFT_OF_MARGIN
                    : NotebookPaperGenerator.HorizontalPosition.RIGHT_OF_MARGIN;
            mLinePositions.put(lineIndex, position);
            mLineTapXmm.put(lineIndex, bitmapX / sx);
        }
        mEditingLineIndex = lineIndex;

        mLineEdit.setText(TextUtils.isEmpty(mLineTexts.get(lineIndex)) ? "" : mLineTexts.get(lineIndex));
        mLineEdit.setSelection(mLineEdit.getText().length());
        mEditorCard.setVisibility(View.VISIBLE);
        mLineEdit.requestFocus();
        renderPaper();
        startCursorBlink();

        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        mLineEdit.post(() -> imm.showSoftInput(mLineEdit, InputMethodManager.SHOW_IMPLICIT));
    }

    private void startCursorBlink() {
        mCursorVisible = true;
        mCursorHandler.removeCallbacks(mCursorBlink);
        mCursorHandler.post(mCursorBlink);
    }

    private void stopCursorBlink() {
        mCursorHandler.removeCallbacks(mCursorBlink);
        mCursorVisible = false;
    }

    /**
     * Commits the current in-progress edit: persists text, hides the editor
     * card and keyboard, stops the cursor, and re-renders the paper without a
     * cursor. Safe to call when not editing (no-op).
     */
    private void commitEdit() {
        if (mEditingLineIndex < 0) return;
        stopCursorBlink();
        mEditingLineIndex = -1;
        mLineEdit.setText("");
        mEditorCard.setVisibility(View.GONE);
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        imm.hideSoftInputFromWindow(mLineEdit.getWindowToken(), 0);
        scheduleDebouncedRender();
    }

    private void clearLine() {
        if (mEditingLineIndex >= 0) {
            mLineTexts.remove(mEditingLineIndex);
            mLinePositions.remove(mEditingLineIndex);
            mLineTapXmm.remove(mEditingLineIndex);
            mLineEdit.setText("");
            commitEdit();
            scheduleDebouncedRender();
        }
    }

    private void clearAll() {
        mLineTexts.clear();
        mLinePositions.clear();
        mLineTapXmm.clear();
        mEditingLineIndex = -1;
        mLineEdit.setText("");
        stopCursorBlink();
        mEditorCard.setVisibility(View.GONE);
        scheduleDebouncedRender();
    }

    private void generatePaper() {
        showLoading(true);
        List<NotebookPaperGenerator.TypedLine> lines = typedLinesCopy();
        mExecutor.execute(() -> {
            Bitmap result = generateWorkingPaper(lines);
            mMain.post(() -> {
                Bitmap old = mPaperImage.getPaperBitmap();
                mPaperImage.setPaperImage(result); // recycles nothing; caller owns lifecycle
                if (old != null && !old.isRecycled() && old != result
                        && old != mCachedTextRender && old != mCursorRender && old != mBlankPaper) {
                    old.recycle();
                }
                showLoading(false);
            });
        });
    }

    private void renderPaper() {
        List<NotebookPaperGenerator.TypedLine> lines = typedLinesCopy();
        final int cursorLineIndex;
        final int cursorOffset;
        if (mEditingLineIndex >= 0) {
            cursorLineIndex = mEditingLineIndex;
            cursorOffset = Math.max(0, Math.min(mLineEdit.getSelectionStart(),
                    mLineEdit.getText().length()));
        } else {
            cursorLineIndex = -1;
            cursorOffset = -1;
        }
        final int w = widthPxForDpi(WORKING_DPI);
        final int h = heightPxForDpi(WORKING_DPI);
        final int topMarginPx = Math.round(NotebookPaperGenerator.TOP_MARGIN_MM * (h / NotebookPaperGenerator.B5_HEIGHT_MM));
        final int lineSpacingPx = Math.round(NotebookPaperGenerator.LINE_SPACING_MM * (h / NotebookPaperGenerator.B5_HEIGHT_MM));
        final float sx = w / (float) NotebookPaperGenerator.B5_WIDTH_MM;
        final float sy = h / (float) NotebookPaperGenerator.B5_HEIGHT_MM;
        mExecutor.execute(() -> {
            Bitmap textBitmap = generateWorkingPaper(lines);
            final Bitmap cursorRender;
            if (cursorLineIndex >= 0) {
                Bitmap copy = textBitmap.copy(Bitmap.Config.ARGB_8888, true);
                Canvas canvas = new Canvas(copy);
                Paint tp = new Paint();
                tp.setAntiAlias(true);
                tp.setSubpixelText(true);
                NotebookPaperGenerator.drawTextCursor(canvas, tp, this, w, h,
                        topMarginPx, lineSpacingPx, sx, sy, lines, cursorLineIndex, cursorOffset);
                cursorRender = copy;
            } else {
                cursorRender = null;
            }
            mMain.post(() -> applyRender(textBitmap, cursorRender));
        });
    }

    private void applyRender(Bitmap textBitmap, Bitmap cursorRender) {
        Bitmap oldText = mCachedTextRender;
        mCachedTextRender = textBitmap;
        Bitmap oldCursor = mCursorRender;
        mCursorRender = cursorRender;
        // Recycle the previous caches. Never recycle a bitmap that is still
        // referenced by the other cache or by the blank-paper cache.
        recycleIfNotInUse(oldText);
        recycleIfNotInUse(oldCursor);
        applyPaperImage();
    }

    private void recycleIfNotInUse(Bitmap b) {
        if (b == null || b.isRecycled()) return;
        if (b == mCachedTextRender || b == mCursorRender || b == mBlankPaper) return;
        b.recycle();
    }

    private void applyPaperImage() {
        Bitmap toShow;
        if (mCursorVisible && mCursorRender != null && mEditingLineIndex >= 0) {
            toShow = mCursorRender;
        } else {
            toShow = mCachedTextRender;
        }
        mPaperImage.setPaperImage(toShow);
    }

    private void scheduleDebouncedRender() {
        mEditHandler.removeCallbacks(mDebounceRender);
        mEditHandler.postDelayed(mDebounceRender, EDIT_DEBOUNCE_MS);
    }

    private Bitmap generateWorkingPaper(List<NotebookPaperGenerator.TypedLine> lines) {
        int w = widthPxForDpi(WORKING_DPI);
        int h = heightPxForDpi(WORKING_DPI);
        if (mBlankPaper == null || mBlankWidth != w || mBlankHeight != h) {
            if (mBlankPaper != null && !mBlankPaper.isRecycled()) {
                mBlankPaper.recycle();
            }
            mBlankPaper = NotebookPaperGenerator.generateBlankPaper(w, h,
                    NotebookPaperGenerator.DEFAULT_BUCKLE_COUNT);
            mBlankWidth = w;
            mBlankHeight = h;
        }

        Bitmap working = mBlankPaper.copy(Bitmap.Config.ARGB_8888, true);
        Canvas canvas = new Canvas(working);
        Paint paint = new Paint();
        paint.setAntiAlias(true);

        float sx = w / NotebookPaperGenerator.B5_WIDTH_MM;
        float sy = h / NotebookPaperGenerator.B5_HEIGHT_MM;
        int topMarginPx = Math.round(NotebookPaperGenerator.TOP_MARGIN_MM * sy);
        int lineSpacingPx = Math.round(NotebookPaperGenerator.LINE_SPACING_MM * sy);

        if (mEditingLineIndex >= 0) {
            int marginLeftPx = Math.round(NotebookPaperGenerator.LEFT_MARGIN_MM * sx);
            paint.setColor(Color.argb(70, 30, 130, 210));
            float highlightY = topMarginPx + mEditingLineIndex * lineSpacingPx;
            canvas.drawRect(marginLeftPx, highlightY, w, highlightY + lineSpacingPx, paint);
        }

        NotebookPaperGenerator.drawTextOnPaper(canvas, paint, this, w, h,
                topMarginPx, lineSpacingPx, sx, sy, lines,
                -1, -1, false);
        return working;
    }

    private List<NotebookPaperGenerator.TypedLine> typedLinesCopy() {
        List<NotebookPaperGenerator.TypedLine> lines = new ArrayList<>(mLineTexts.size());
        for (int i = 0; i < mLineTexts.size(); i++) {
            int index = mLineTexts.keyAt(i);
            lines.add(new NotebookPaperGenerator.TypedLine(index,
                    mLineTexts.valueAt(i),
                    mLinePositions.get(index,
                            NotebookPaperGenerator.HorizontalPosition.RIGHT_OF_MARGIN),
                    mLineTapXmm.get(index, Float.NaN)));
        }
        return lines;
    }

    private int widthPxForDpi(float dpi) {
        return Math.round((NotebookPaperGenerator.B5_WIDTH_MM / MM_PER_INCH) * dpi);
    }

    private int heightPxForDpi(float dpi) {
        return Math.round((NotebookPaperGenerator.B5_HEIGHT_MM / MM_PER_INCH) * dpi);
    }

    private void showLoading(boolean loading) {
        mProgressBar.setVisibility(loading ? View.VISIBLE : View.GONE);
    }

    private void loadNotes() {
        File file = new File(getFilesDir(), NOTES_FILE);
        if (!file.exists()) return;
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = r.readLine()) != null) {
                int firstTab = line.indexOf('\t');
                if (firstTab < 0) continue;
                int secondTab = line.indexOf('\t', firstTab + 1);
                int index = Integer.parseInt(line.substring(0, firstTab));
                String text;
                if (secondTab < 0) {
                    text = line.substring(firstTab + 1).replace("\u0001", "\n");
                } else {
                    text = line.substring(firstTab + 1, secondTab).replace("\u0001", "\n");
                }
                NotebookPaperGenerator.HorizontalPosition position =
                        NotebookPaperGenerator.HorizontalPosition.RIGHT_OF_MARGIN;
                if (secondTab >= 0 && secondTab + 1 < line.length()) {
                    try {
                        int ordinal = Integer.parseInt(line.substring(secondTab + 1));
                        NotebookPaperGenerator.HorizontalPosition[] values =
                                NotebookPaperGenerator.HorizontalPosition.values();
                        if (ordinal >= 0 && ordinal < values.length) {
                            position = values[ordinal];
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
                mLineTexts.put(index, text);
                mLinePositions.put(index, position);
            }
        } catch (IOException | NumberFormatException ignored) {
        }
    }

    private void saveNotes() {
        File file = new File(getFilesDir(), NOTES_FILE);
        try (PrintWriter w = new PrintWriter(new FileWriter(file))) {
            for (int i = 0; i < mLineTexts.size(); i++) {
                int index = mLineTexts.keyAt(i);
                String text = mLineTexts.valueAt(i);
                if (text == null) continue;
                NotebookPaperGenerator.HorizontalPosition position =
                        mLinePositions.get(index,
                                NotebookPaperGenerator.HorizontalPosition.RIGHT_OF_MARGIN);
                w.println(index + "\t" + text.replace("\n", "\u0001") + "\t"
                        + position.ordinal());
            }
        } catch (IOException ignored) {
        }
    }

    private void saveToGallery() {
        showLoading(true);
        mExecutor.execute(() -> {
            int w = widthPxForDpi(SAVE_DPI);
            int h = heightPxForDpi(SAVE_DPI);
            Bitmap highRes = NotebookPaperGenerator.generate(this, w, h,
                    NotebookPaperGenerator.DEFAULT_BUCKLE_COUNT, typedLinesCopy());
            Uri uri = null;
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, "Notebook Paper.png");
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                Uri imageUri = getContentResolver().insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (imageUri != null) {
                    try (OutputStream os = getContentResolver().openOutputStream(imageUri)) {
                        if (os != null) highRes.compress(Bitmap.CompressFormat.PNG, 100, os);
                        uri = imageUri;
                    } catch (IOException ignored) {
                        uri = null;
                    }
                }
            } catch (SecurityException ignored) {
                uri = null;
            }
            highRes.recycle();
            final Uri finalUri = uri;
            mMain.post(() -> {
                showLoading(false);
                Toast.makeText(this,
                        finalUri != null ? R.string.msg_saved : R.string.msg_save_failed,
                        Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void sharePaper() {
        showLoading(true);
        mExecutor.execute(() -> {
            int w = widthPxForDpi(SAVE_DPI);
            int h = heightPxForDpi(SAVE_DPI);
            Bitmap highRes = NotebookPaperGenerator.generate(this, w, h,
                    NotebookPaperGenerator.DEFAULT_BUCKLE_COUNT, typedLinesCopy());
            File cacheFile = new File(getCacheDir(), "notebook-paper.png");
            Uri uri = null;
            try (FileOutputStream os = new FileOutputStream(cacheFile)) {
                highRes.compress(Bitmap.CompressFormat.PNG, 100, os);
                uri = FileProvider.getUriForFile(this,
                        "com.notebookpaper.android.app.fileprovider", cacheFile);
            } catch (IOException ignored) {
                uri = null;
            }
            highRes.recycle();
            final Uri finalUri = uri;
            mMain.post(() -> {
                showLoading(false);
                if (finalUri == null) {
                    Toast.makeText(this, R.string.msg_save_failed, Toast.LENGTH_SHORT).show();
                    return;
                }
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("image/png");
                share.putExtra(Intent.EXTRA_STREAM, finalUri);
                share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(share, getString(R.string.share_chooser_title)));
            });
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        commitEdit();
        saveNotes();
        mEditHandler.removeCallbacks(mDebounceRender);
    }

    @Override
    protected void onResume() {
        super.onResume();
    }

    @Override
    protected void onDestroy() {
        mEditHandler.removeCallbacksAndMessages(null);
        mCursorHandler.removeCallbacksAndMessages(null);
        mExecutor.shutdownNow();
        Bitmap current = mPaperImage.getPaperBitmap();
        for (Bitmap b : new Bitmap[]{mCursorRender, mCachedTextRender, mBlankPaper}) {
            if (b != null && !b.isRecycled() && b != current) {
                b.recycle();
            }
        }
        mCursorRender = null;
        mCachedTextRender = null;
        mBlankPaper = null;
        if (current != null && !current.isRecycled()) {
            current.recycle();
        }
        super.onDestroy();
    }

    private void toggleZoom() {
        if (mPaperImage.isFullSize()) {
            mPaperImage.zoomToCenter();
        } else {
            mPaperImage.zoomToFullSize();
        }
    }
}
