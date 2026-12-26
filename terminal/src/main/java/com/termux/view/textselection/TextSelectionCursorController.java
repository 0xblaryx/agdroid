/*
 * Modified by the agdroid authors (2026) from Termux terminal-view v0.118.3 (Apache License 2.0):
 * a selection that lies in one web link offers Open link and Copy link (TerminalLinks.selected), as agterm's iPhone app does;
 * a long press selects a link or a word (TerminalWords) and dragging before the lift adds words, as that app does;
 * no More item: it opened the Termux app's context menu, which agdroid does not have;
 * floating toolbar anchor and handle drags map through TerminalView's unified viewport transform and keep wide characters whole.
 */
package com.termux.view.textselection;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.ActionMode;
import android.view.InputDevice;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.Nullable;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.WcWidth;
import com.termux.view.R;
import com.termux.view.TerminalLinks;
import com.termux.view.TerminalView;
import com.termux.view.TerminalWords;

public class TextSelectionCursorController implements CursorController {

    private final TerminalView terminalView;
    private final TextSelectionHandleView mStartHandle, mEndHandle;
    private String mStoredSelectedText;
    private boolean mIsSelectingText = false;
    private long mShowStartTime = System.currentTimeMillis();

    private final int mHandleHeight;
    private int mSelX1 = -1, mSelX2 = -1, mSelY1 = -1, mSelY2 = -1;
    private final int[] mEffectiveRange = new int[4];

    /** The first word, while the finger that selected it is down: first column and row, last column and row. */
    private int[] mWord;

    private ActionMode mActionMode;
    public final int ACTION_COPY = 1;
    public final int ACTION_PASTE = 2;
    public final int ACTION_MORE = 3;
    public final int ACTION_OPEN_LINK = 4;
    public final int ACTION_COPY_LINK = 5;

    public TextSelectionCursorController(TerminalView terminalView) {
        this.terminalView = terminalView;
        mStartHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.LEFT);
        mEndHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.RIGHT);

        mHandleHeight = Math.max(mStartHandle.getHandleHeight(), mEndHandle.getHandleHeight());
    }

    @Override
    public void show(MotionEvent event) {
        if (!setInitialTextSelectionPosition(event)) return;
        mStartHandle.positionAtCursor(mSelX1, mSelY1, true);
        mEndHandle.positionAtCursor(mSelX2 + 1, mSelY2, true);

        setActionModeCallBacks();
        mShowStartTime = System.currentTimeMillis();
        mIsSelectingText = true;
    }

    @Override
    public boolean hide() {
        if (!isActive()) return false;

        // prevent hide calls right after a show call, like long pressing the down key
        // 300ms seems long enough that it wouldn't cause hide problems if action button
        // is quickly clicked after the show, otherwise decrease it
        if (System.currentTimeMillis() - mShowStartTime < 300) {
            return false;
        }

        return forceHide();
    }

    /** Immediately hides selection handles and action mode (used by explicit toolbar actions). */
    public boolean forceHide() {
        if (!isActive()) return false;

        mStartHandle.hide();
        mEndHandle.hide();

        if (mActionMode != null) {
            // This will hide the TextSelectionCursorController
            mActionMode.finish();
        }

        mSelX1 = mSelY1 = mSelX2 = mSelY2 = -1;
        mWord = null;
        mIsSelectingText = false;

        return true;
    }

    @Override
    public void render() {
        if (!isActive()) return;

        mStartHandle.positionAtCursor(mSelX1, mSelY1, false);
        mEndHandle.positionAtCursor(mSelX2 + 1, mSelY2, false);

        if (mActionMode != null) {
            mActionMode.invalidate();
        }
    }

    /** Adds or removes Open link and Copy link to match the selection; true when the menu changed. */
    private boolean linkItems(Menu menu) {
        boolean link = selectedLink() != null;
        if (link == (menu.findItem(ACTION_OPEN_LINK) != null)) return false;
        if (link) {
            int show = MenuItem.SHOW_AS_ACTION_IF_ROOM | MenuItem.SHOW_AS_ACTION_WITH_TEXT;
            menu.add(Menu.NONE, ACTION_OPEN_LINK, 1, R.string.open_link).setShowAsAction(show);
            menu.add(Menu.NONE, ACTION_COPY_LINK, 2, R.string.copy_link).setShowAsAction(show);
        } else {
            menu.removeItem(ACTION_OPEN_LINK);
            menu.removeItem(ACTION_COPY_LINK);
        }
        return true;
    }

    /**
     * Projects the logical selection onto rows visible above any bottom cover into {@code out = [x1, y1, x2, y2]}.
     * Returns false when the visible intersection is empty (full cover or selection entirely under cover).
     */
    private boolean effectiveVisibleRange(int[] out) {
        if (!isActive() || terminalView.mEmulator == null) return false;
        int x1 = mSelX1, y1 = mSelY1, x2 = mSelX2, y2 = mSelY2;
        if (terminalView.getBottomCover() > 0) {
            if (terminalView.getVisibleHeight() <= 0) return false;
            int maxRow = terminalView.getMaxVisibleRow();
            if (maxRow < terminalView.getMinVisibleRow() || y1 > maxRow) return false;
            if (y2 > maxRow) {
                int maxCol = terminalView.mEmulator.mColumns - 1;
                y2 = maxRow;
                x2 = widenColumn(terminalView.mEmulator.getScreen(), y2, maxCol, true);
                if (y1 == y2 && x1 > x2) return false;
            }
        }
        out[0] = x1;
        out[1] = y1;
        out[2] = x2;
        out[3] = y2;
        return true;
    }

    /** The link the effective visible selection lies in, blanks at its ends left out, or null. */
    @Nullable
    private String selectedLink() {
        if (!effectiveVisibleRange(mEffectiveRange)) return null;
        TerminalBuffer screen = terminalView.mEmulator.getScreen();
        int columns = terminalView.mEmulator.mColumns;
        int x1 = mEffectiveRange[0], y1 = mEffectiveRange[1], x2 = mEffectiveRange[2], y2 = mEffectiveRange[3];
        while ((y1 < y2 || x1 < x2) && blank(screen, x1, y1)) if (++x1 >= columns) { x1 = 0; y1++; }
        while ((y1 < y2 || x1 < x2) && blank(screen, x2, y2)) if (--x2 < 0) { x2 = columns - 1; y2--; }
        int maxRow = terminalView.getBottomCover() > 0 ? terminalView.getMaxVisibleRow() : terminalView.mEmulator.mRows - 1;
        return TerminalLinks.selected(screen, columns, terminalView.mEmulator.mRows, x1, y1, x2, y2, maxRow);
    }

    private static boolean blank(TerminalBuffer screen, int x, int y) {
        return screen.getSelectedText(x, y, x, y).trim().isEmpty();
    }

    public boolean setInitialTextSelectionPosition(MotionEvent event) {
        int[] cell = terminalView.getColumnAndRow(event, true);
        if (terminalView.getBottomCover() > 0 && cell[1] > terminalView.getMaxVisibleRow()) {
            mWord = null;
            return false;
        }
        mWord = wordAtCell(cell[0], cell[1], false);
        select(mWord);
        return true;
    }

    private int[] wordAtCell(int rawCol, int rawRow, boolean clampToMaxVisible) {
        int minRow = terminalView.getMinVisibleRow();
        int maxRow = clampToMaxVisible && terminalView.getBottomCover() > 0
            ? terminalView.getMaxVisibleRow()
            : terminalView.mEmulator.mRows - 1;
        int row = Math.max(minRow, Math.min(rawRow, maxRow));
        int maxCol = terminalView.mEmulator.mColumns - 1;
        int col = Math.max(0, Math.min(rawCol, maxCol));
        return TerminalWords.at(terminalView.mEmulator.getScreen(), terminalView.mEmulator.mColumns, terminalView.mEmulator.mRows, col, row);
    }

    /** Re-renders handles and action mode after cover or viewport geometry changes without mutating logical anchors. */
    public void onViewportChanged() {
        if (!isActive() || terminalView.mEmulator == null) return;
        render();
        terminalView.invalidate();
    }

    private void select(int[] range) {
        mSelX1 = range[0];
        mSelY1 = range[1];
        mSelX2 = range[2];
        mSelY2 = range[3];
    }

    private static boolean before(int x, int y, int otherX, int otherY) {
        return y < otherY || y == otherY && x < otherX;
    }

    /** The finger that started the selection has not lifted yet: dragging it adds whole words to the first one. */
    public void drag(MotionEvent event) {
        if (mWord == null) return;
        if (event.getActionMasked() != MotionEvent.ACTION_MOVE) {
            mWord = null;
            return;
        }
        int[] cell = terminalView.getColumnAndRow(event, true);
        if (terminalView.getBottomCover() > 0) {
            int visibleHeight = terminalView.getVisibleHeight();
            int maxRow = terminalView.getMaxVisibleRow();
            if (visibleHeight <= 0 || maxRow < terminalView.getMinVisibleRow()) return;
            if ((event.getY() >= visibleHeight || cell[1] > maxRow) && mWord[1] > maxRow) {
                // Keep wholly covered originating drags inactive until the finger crosses back into visible rows.
                return;
            }
        }
        int[] word = wordAtCell(cell[0], cell[1], true);
        boolean starts = before(word[0], word[1], mWord[0], mWord[1]);
        boolean ends = before(mWord[2], mWord[3], word[2], word[3]);
        select(new int[] { starts ? word[0] : mWord[0], starts ? word[1] : mWord[1], ends ? word[2] : mWord[2], ends ? word[3] : mWord[3] });
        terminalView.invalidate();
    }

    public void setActionModeCallBacks() {
        final ActionMode.Callback callback = new ActionMode.Callback() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                int show = MenuItem.SHOW_AS_ACTION_IF_ROOM | MenuItem.SHOW_AS_ACTION_WITH_TEXT;

                ClipboardManager clipboard = (ClipboardManager) terminalView.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
                menu.add(Menu.NONE, ACTION_COPY, Menu.NONE, R.string.copy_text).setEnabled(!getSelectedText().isEmpty()).setShowAsAction(show);
                menu.add(Menu.NONE, ACTION_PASTE, Menu.NONE, R.string.paste_text).setEnabled(clipboard != null && clipboard.hasPrimaryClip()).setShowAsAction(show);
                linkItems(menu);
                return true;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                MenuItem copy = menu.findItem(ACTION_COPY);
                if (copy != null) copy.setEnabled(!getSelectedText().isEmpty());
                return false;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                if (!isActive()) {
                    // Fix issue where the dialog is pressed while being dismissed.
                    return true;
                }

                switch (item.getItemId()) {
                    case ACTION_COPY:
                        String selectedText = getSelectedText();
                        if (!selectedText.isEmpty()) {
                            terminalView.mTermSession.onCopyTextToClipboard(selectedText);
                        }
                        terminalView.stopTextSelectionMode(true);
                        break;
                    case ACTION_PASTE:
                        terminalView.stopTextSelectionMode(true);
                        terminalView.mTermSession.onPasteTextFromClipboard();
                        break;
                    case ACTION_OPEN_LINK: {
                        String link = selectedLink();
                        terminalView.stopTextSelectionMode(true);
                        if (link != null) terminalView.mClient.onOpenLink(link);
                        break;
                    }
                    case ACTION_COPY_LINK: {
                        String link = selectedLink();
                        terminalView.stopTextSelectionMode(true);
                        if (link != null) terminalView.mTermSession.onCopyTextToClipboard(link);
                        break;
                    }
                }

                return true;
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
            }

        };

        mActionMode = terminalView.startActionMode(new ActionMode.Callback2() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                return callback.onCreateActionMode(mode, menu);
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                // a moved handle or cover growth can change copy eligibility or link membership
                MenuItem copy = menu.findItem(ACTION_COPY);
                boolean copyChanged = false;
                if (copy != null) {
                    boolean canCopy = !getSelectedText().isEmpty();
                    if (copy.isEnabled() != canCopy) {
                        copy.setEnabled(canCopy);
                        copyChanged = true;
                    }
                }
                return linkItems(menu) || copyChanged;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                return callback.onActionItemClicked(mode, item);
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                // Ignore.
            }

            @Override
            public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                getContentRect(outRect);
            }
        }, ActionMode.TYPE_FLOATING);
    }

    /** Anchor rect for the floating selection toolbar in {@link TerminalView} coordinates through the active transform. */
    public void getContentRect(Rect outRect) {
        if (!effectiveVisibleRange(mEffectiveRange)) {
            outRect.setEmpty();
            return;
        }
        int sx1 = mEffectiveRange[0], sy1 = mEffectiveRange[1], sx2 = mEffectiveRange[2], sy2 = mEffectiveRange[3];
        int x1 = terminalView.getPointX(sx1);
        int x2 = terminalView.getPointX(sx2 + 1);
        if (sy1 != sy2) {
            int leftEdge = terminalView.getPointX(0);
            int rightEdge = terminalView.getPointX(terminalView.mEmulator.mColumns);
            int lo = Math.min(Math.min(x1, x2), leftEdge);
            int hi = Math.max(Math.max(x1, x2), rightEdge);
            x1 = lo;
            x2 = hi;
        } else if (x1 > x2) {
            int tmp = x1;
            x1 = x2;
            x2 = tmp;
        }

        int top = terminalView.getPointY(sy1);
        int bottom = terminalView.getPointY(sy2 + 1) + mHandleHeight;
        int visibleWidth = terminalView.getWidth();
        int visibleBottom = terminalView.getVisibleHeight();
        x1 = Math.max(0, Math.min(x1, visibleWidth));
        x2 = Math.max(x1, Math.min(x2, visibleWidth));
        top = Math.max(0, Math.min(top, visibleBottom));
        bottom = Math.max(top, Math.min(bottom, visibleBottom));

        outRect.set(x1, top, x2, bottom);
    }

    @Override
    public void updatePosition(TextSelectionHandleView handle, int x, int y) {
        if (!isActive() || terminalView.mEmulator == null) return;
        TerminalBuffer screen = terminalView.mEmulator.getScreen();
        final int scrollRows = screen.getActiveRows() - terminalView.mEmulator.mRows;
        final int maxCol = terminalView.mEmulator.mColumns - 1;
        final boolean hasCover = terminalView.getBottomCover() > 0;
        final int maxRow = terminalView.getMaxVisibleRow();
        final int rawRow = terminalView.getCursorY(y);

        if (hasCover) {
            int visibleHeight = terminalView.getVisibleHeight();
            if (visibleHeight <= 0 || maxRow < terminalView.getMinVisibleRow()) {
                terminalView.invalidate();
                return;
            }
            // Check physical tip Y against visibleHeight separately from the half-cell-snapped row:
            // a tip physically at/below the cover when the stationary anchor is also covered must not invent text.
            int stationaryRow = handle == mStartHandle ? mSelY2 : mSelY1;
            if ((y >= visibleHeight || rawRow > maxRow) && stationaryRow > maxRow) {
                terminalView.invalidate();
                return;
            }
        }

        if (handle == mStartHandle) {
            mSelX1 = terminalView.getCursorX(x);
            mSelY1 = rawRow;
            if (mSelX1 < 0) {
                mSelX1 = 0;
            } else if (mSelX1 > maxCol) {
                mSelX1 = maxCol;
            }

            if (mSelY1 < -scrollRows) {
                mSelY1 = -scrollRows;
            } else if (mSelY1 > maxRow) {
                mSelY1 = maxRow;
            }

            if (mSelY1 > mSelY2) {
                mSelY1 = mSelY2;
            }
            if (mSelY1 == mSelY2 && mSelX1 > mSelX2) {
                mSelX1 = mSelX2;
            }

            if (!terminalView.mEmulator.isAlternateBufferActive()) {
                int topRow = terminalView.getTopRow();

                if (mSelY1 <= topRow) {
                    topRow--;
                    if (topRow < -scrollRows) {
                        topRow = -scrollRows;
                    }
                } else if (mSelY1 >= topRow + terminalView.mEmulator.mRows) {
                    topRow++;
                    if (topRow > 0) {
                        topRow = 0;
                    }
                }

                terminalView.setTopRow(topRow);
            }

            mSelX1 = widenColumn(screen, mSelY1, mSelX1, false);
            if (mSelY1 == mSelY2 && mSelX1 > mSelX2) {
                mSelX1 = widenColumn(screen, mSelY2, mSelX2, false);
            }

        } else {
            mSelX2 = terminalView.getEndCursorX(x);
            mSelY2 = rawRow;
            if (mSelX2 < 0) {
                mSelX2 = 0;
            } else if (mSelX2 > maxCol) {
                mSelX2 = maxCol;
            }

            if (mSelY2 < -scrollRows) {
                mSelY2 = -scrollRows;
            } else if (mSelY2 > maxRow) {
                mSelY2 = maxRow;
            }

            if (mSelY1 > mSelY2) {
                mSelY2 = mSelY1;
            }
            if (mSelY1 == mSelY2 && mSelX1 > mSelX2) {
                mSelX2 = mSelX1;
            }

            if (!terminalView.mEmulator.isAlternateBufferActive()) {
                int topRow = terminalView.getTopRow();

                if (mSelY2 <= topRow) {
                    topRow--;
                    if (topRow < -scrollRows) {
                        topRow = -scrollRows;
                    }
                } else if (mSelY2 >= topRow + terminalView.mEmulator.mRows) {
                    topRow++;
                    if (topRow > 0) {
                        topRow = 0;
                    }
                }

                terminalView.setTopRow(topRow);
            }

            mSelX2 = widenColumn(screen, mSelY2, mSelX2, true);
            if (mSelY1 == mSelY2 && mSelX2 < mSelX1) {
                mSelX2 = widenColumn(screen, mSelY1, mSelX1, true);
            }
        }

        terminalView.invalidate();
    }

    /** Keeps a wide character whole: start snaps to its lead column, end snaps to its trailing column. */
    private int widenColumn(TerminalBuffer screen, int cy, int cx, boolean isEnd) {
        TerminalRow row = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(cy));
        int used = row.getSpaceUsed();
        for (int i = 0, col = 0; i < used; ) {
            char ch1 = row.mText[i++];
            int cp = Character.isHighSurrogate(ch1) && i < used ? Character.toCodePoint(ch1, row.mText[i++]) : ch1;
            int wc = WcWidth.width(cp);
            if (wc <= 0) continue;
            int end = col + wc - 1;
            if (cx >= col && cx <= end) {
                return Math.min(terminalView.mEmulator.mColumns - 1, isEnd ? end : col);
            }
            col += wc;
        }
        return cx;
    }

    public void decrementYTextSelectionCursors(int decrement) {
        mSelY1 -= decrement;
        mSelY2 -= decrement;
        if (mWord != null) {
            mWord[1] -= decrement;
            mWord[3] -= decrement;
        }
    }

    public boolean onTouchEvent(MotionEvent event) {
        return false;
    }

    public void onTouchModeChanged(boolean isInTouchMode) {
        if (!isInTouchMode) {
            terminalView.stopTextSelectionMode();
        }
    }

    @Override
    public void onDetached() {
    }

    @Override
    public boolean isActive() {
        return mIsSelectingText;
    }

    public void getSelectors(int[] sel) {
        if (sel == null || sel.length != 4) {
            return;
        }
        if (!effectiveVisibleRange(mEffectiveRange)) {
            sel[0] = sel[1] = sel[2] = sel[3] = -1;
            return;
        }
        sel[0] = mEffectiveRange[1];
        sel[1] = mEffectiveRange[3];
        sel[2] = mEffectiveRange[0];
        sel[3] = mEffectiveRange[2];
    }

    /** Get the currently selected text projected onto visible rows when a bottom cover is active. */
    public String getSelectedText() {
        if (!effectiveVisibleRange(mEffectiveRange)) return "";
        return terminalView.mEmulator.getSelectedText(mEffectiveRange[0], mEffectiveRange[1], mEffectiveRange[2], mEffectiveRange[3]);
    }

    /** Get the selected text stored before "MORE" button was pressed on the context menu. */
    @Nullable
    public String getStoredSelectedText() {
        return mStoredSelectedText;
    }

    /** Unset the selected text stored before "MORE" button was pressed on the context menu. */
    public void unsetStoredSelectedText() {
        mStoredSelectedText = null;
    }

    public ActionMode getActionMode() {
        return mActionMode;
    }

    /**
     * @return true if this controller is currently used to move the start selection.
     */
    public boolean isSelectionStartDragged() {
        return mStartHandle.isDragging();
    }

    /**
     * @return true if this controller is currently used to move the end selection.
     */
    public boolean isSelectionEndDragged() {
        return mEndHandle.isDragging();
    }

    /** True while either the originating long-press finger or a selection handle is actively dragging. */
    public boolean isActivelyDragging() {
        return mWord != null || mStartHandle.isDragging() || mEndHandle.isDragging();
    }

}
