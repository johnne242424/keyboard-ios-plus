// SPDX-License-Identifier: GPL-3.0-only
package hu.keyboard.proof.keyboard;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Highlights text as a finger drags from Backspace, character by character horizontally and line by line vertically,
 * then deletes the highlighted block on release (or restores the cursor if the gesture is cancelled).
 */
public final class DeleteSelection {
  /** Characters fetched around the active edge for character and fallback-line boundary lookup. */
  private static final int SNAPSHOT_WINDOW = 2048;

  /** Grapheme cluster boundary (keeps multi-codepoint emoji and combining marks together). */
  private static final Pattern CHARACTER = Pattern.compile("\\X");

  public enum Direction { LEFT, RIGHT, UP, DOWN }

  /** The text field as seen by a delete-drag gesture. */
  public interface Target {
    /**
     * Text around the selection, with {@code selectionStart <= selectionEnd} relative to {@code text} and
     * {@code offset} giving the document position of {@code text.charAt(0)}.
     */
    record Snapshot(String text, int offset, int selectionStart, int selectionEnd) {}

    Snapshot snapshot(int before, int after);

    String before(int length);

    boolean hasSelection();

    boolean setSelection(int anchor, int focus);

    void extendByKey(Direction direction);

    void collapseRight();

    void deleteSelected();

    boolean multiline();
  }

  private final Target target;
  private boolean active;
  private int initialStart = -1, initialEnd = -1;
  private int anchor = -1, focus = -1;
  private int desiredColumn = -1;
  private boolean backwardSelectionSupported = true;
  private boolean awaitingBackwardCheck;
  private int fallbackSelectedChars;
  private int fallbackUpLines;

  public DeleteSelection(Target target) {
    this.target = target;
  }

  public boolean active() {
    return active;
  }

  /** Begins a delete-drag selection at the current cursor (or extending any existing selection). */
  public void start() {
    reset();
    active = true;
    Target.Snapshot snap = target.snapshot(SNAPSHOT_WINDOW, SNAPSHOT_WINDOW);
    if (snap != null) {
      initialStart = snap.offset() + snap.selectionStart();
      initialEnd = snap.offset() + snap.selectionEnd();
      anchor = Math.max(initialStart, initialEnd);
      focus = Math.min(initialStart, initialEnd);
    }
  }

  /**
   * Moves the leading edge of the highlight by whole characters horizontally and lines vertically. Negative values
   * expand left and up; positive values shrink back towards the anchor and never cross past it.
   *
   * @return whether the selection changed
   */
  public boolean step(int columns, int rows) {
    if (!active || (columns == 0 && rows == 0)) return false;
    boolean changed = false;
    if (anchor >= 0) {
      if (columns != 0) {
        desiredColumn = -1;
        changed |= stepChars(columns);
      }
      if (rows != 0 && target.multiline()) changed |= stepLines(rows);
    } else {
      if (columns != 0) changed |= stepCharsFallback(columns);
      if (rows != 0 && target.multiline()) changed |= stepLinesFallback(rows);
    }
    return changed;
  }

  /** Tracks asynchronous editor updates from Shift+DPAD and prevents downward drags from crossing the anchor. */
  public void selectionUpdated(int newStart, int newEnd) {
    if (!active || anchor < 0 || newStart < 0 || newEnd < 0) return;
    if (awaitingBackwardCheck && newStart != newEnd) {
      awaitingBackwardCheck = false;
      if (newStart < newEnd && newEnd == anchor) backwardSelectionSupported = false;
    }
    int high = Math.max(newStart, newEnd);
    int low = Math.min(newStart, newEnd);
    if (high > anchor) {
      focus = anchor;
      target.setSelection(anchor, anchor);
      return;
    }
    if (high == anchor) focus = low;
  }

  /**
   * Deletes the highlighted text on release. Returns true if text was deleted, false if the highlight was shrunk back
   * to nothing.
   */
  public boolean commit() {
    if (!active) return false;
    active = false;
    if (anchor >= 0) {
      Target.Snapshot snap = target.snapshot(0, 0);
      if (snap != null) {
        int start = snap.offset() + snap.selectionStart();
        int end = snap.offset() + snap.selectionEnd();
        if (end > anchor) {
          target.setSelection(anchor, anchor);
          reset();
          return false;
        }
        if (start == end) {
          reset();
          return false;
        }
      } else if (!target.hasSelection()) {
        reset();
        return false;
      }
      target.deleteSelected();
      reset();
      return true;
    }
    boolean had = target.hasSelection() || fallbackSelectedChars > 0 || fallbackUpLines > 0;
    if (had) target.deleteSelected();
    reset();
    return had;
  }

  /** Aborts the gesture without deleting, restoring the selection that existed before the drag. */
  public void cancel() {
    if (!active) return;
    active = false;
    if (anchor >= 0 && initialStart >= 0 && initialEnd >= 0) {
      target.setSelection(initialStart, initialEnd);
    } else if (fallbackSelectedChars > 0 || fallbackUpLines > 0 || target.hasSelection()) {
      target.collapseRight();
    }
    reset();
  }

  /** Drops gesture state without touching the editor (for example when switching fields). */
  public void reset() {
    active = false;
    initialStart = initialEnd = -1;
    anchor = focus = -1;
    desiredColumn = -1;
    backwardSelectionSupported = true;
    awaitingBackwardCheck = false;
    fallbackSelectedChars = 0;
    fallbackUpLines = 0;
  }

  private void syncFocus(Target.Snapshot snap) {
    int realStart = snap.offset() + snap.selectionStart();
    int realEnd = snap.offset() + snap.selectionEnd();
    if (realEnd > anchor) {
      focus = anchor;
      target.setSelection(anchor, anchor);
    } else if (realEnd == anchor) {
      focus = realStart;
    }
  }

  private boolean stepChars(int columns) {
    if (columns > 0 && focus >= anchor) return false;
    if (columns < 0 && focus <= 0) return false;
    Target.Snapshot snap = target.snapshot(columns < 0 ? SNAPSHOT_WINDOW : 0, columns > 0 ? SNAPSHOT_WINDOW : 0);
    if (snap == null) return stepCharsFallback(columns);
    syncFocus(snap);
    if (columns > 0 && focus >= anchor) return false;
    if (columns < 0 && focus <= 0) return false;
    String text = snap.text();
    int relFocus = clamp(focus - snap.offset(), 0, text.length());
    int relLimit = clamp(anchor - snap.offset(), 0, text.length());
    int nextRel = relFocus;
    if (columns < 0) {
      for (int i = 0; i < -columns && nextRel > 0; i++) nextRel = stepCharLeft(text, nextRel);
    } else {
      for (int i = 0; i < columns && nextRel < relLimit; i++) nextRel = stepCharRight(text, nextRel, relLimit);
    }
    int nextFocus = Math.min(anchor, snap.offset() + nextRel);
    if (nextFocus == focus) return false;
    focus = nextFocus;
    awaitingBackwardCheck = focus < anchor;
    return target.setSelection(anchor, focus);
  }

  private boolean stepLines(int rows) {
    boolean up = rows < 0;
    int before = up ? (backwardSelectionSupported ? 1 : SNAPSHOT_WINDOW) : 0;
    int after = !up && !backwardSelectionSupported ? SNAPSHOT_WINDOW : 0;
    Target.Snapshot snap = target.snapshot(before, after);
    if (snap != null) syncFocus(snap);
    if (up && focus <= 0) return false;
    if (!up && focus >= anchor) return false;
    if (backwardSelectionSupported) {
      target.extendByKey(up ? Direction.UP : Direction.DOWN);
      return true;
    }
    if (snap == null) return false;
    String text = snap.text();
    int relFocus = clamp(focus - snap.offset(), 0, text.length());
    int relLimit = clamp(anchor - snap.offset(), 0, text.length());
    if (desiredColumn < 0) desiredColumn = columnInLine(text, relFocus);
    int nextRel = up ? stepLineUp(text, relFocus, desiredColumn) : stepLineDown(text, relFocus, relLimit, desiredColumn);
    int nextFocus = Math.min(anchor, snap.offset() + nextRel);
    if (nextFocus == focus) return false;
    focus = nextFocus;
    return target.setSelection(anchor, focus);
  }

  private boolean stepCharsFallback(int columns) {
    boolean changed = false;
    if (columns < 0) {
      int wanted = -columns;
      String before = target.before(wanted * 16);
      int available = Math.min(wanted, graphemeCount(before));
      for (int i = 0; i < available; i++) {
        target.extendByKey(Direction.LEFT);
        fallbackSelectedChars++;
        changed = true;
      }
    } else {
      for (int i = 0; i < columns && fallbackSelectedChars > 0; i++) {
        target.extendByKey(Direction.RIGHT);
        fallbackSelectedChars--;
        changed = true;
      }
    }
    return changed;
  }

  private boolean stepLinesFallback(int rows) {
    if (rows < 0) {
      if (target.before(1).isEmpty()) return false;
      target.extendByKey(Direction.UP);
      fallbackUpLines++;
      return true;
    }
    if (fallbackUpLines <= 0) return false;
    target.extendByKey(Direction.DOWN);
    fallbackUpLines--;
    return true;
  }

  private static int clamp(int value, int low, int high) {
    return Math.max(low, Math.min(high, value));
  }

  /** Moves one user-perceived character (grapheme cluster) to the left. */
  public static int stepCharLeft(CharSequence text, int pos) {
    int end = clamp(pos, 0, text.length());
    return end == 0 ? 0 : prevGrapheme(text, end);
  }

  /** Symmetric inverse of {@link #stepCharLeft}: moves one grapheme cluster to the right up to {@code limit}. */
  public static int stepCharRight(CharSequence text, int pos, int limit) {
    int max = clamp(limit, 0, text.length());
    int start = clamp(pos, 0, max);
    return start >= max ? max : nextGrapheme(text, start, max);
  }

  /** Moves up one newline-delimited line, keeping {@code desiredCol} where possible, or to 0 on the first line. */
  public static int stepLineUp(CharSequence text, int pos, int desiredCol) {
    int at = clamp(pos, 0, text.length());
    if (at == 0) return 0;
    int lineStart = lineStart(text, at);
    if (lineStart == 0) return 0;
    int prevEnd = lineStart - 1;
    int prevStart = lineStart(text, prevEnd);
    int target = Math.min(prevEnd, prevStart + Math.max(0, desiredCol));
    return alignSurrogate(text, target, prevStart);
  }

  /** Moves down one newline-delimited line up to {@code limit}, keeping {@code desiredCol} where possible. */
  public static int stepLineDown(CharSequence text, int pos, int limit, int desiredCol) {
    int max = clamp(limit, 0, text.length());
    int at = clamp(pos, 0, max);
    if (at >= max) return max;
    int nextNl = indexOfNewline(text, at, max);
    if (nextNl < 0) return max;
    int nextStart = nextNl + 1;
    if (nextStart >= max) return max;
    int nextEnd = indexOfNewline(text, nextStart, max);
    if (nextEnd < 0) nextEnd = max;
    int target = Math.min(nextEnd, nextStart + Math.max(0, desiredCol));
    return Math.min(max, alignSurrogate(text, target, nextStart));
  }

  /** Counts user-perceived characters (grapheme clusters) in {@code text}. */
  public static int graphemeCount(CharSequence text) {
    Matcher matcher = CHARACTER.matcher(text);
    int count = 0;
    while (matcher.find()) count++;
    return count;
  }

  private static int columnInLine(CharSequence text, int pos) {
    return pos - lineStart(text, pos);
  }

  private static int lineStart(CharSequence text, int pos) {
    for (int i = pos - 1; i >= 0; i--) {
      if (text.charAt(i) == '\n') return i + 1;
    }
    return 0;
  }

  private static int indexOfNewline(CharSequence text, int from, int limit) {
    for (int i = from; i < limit; i++) {
      if (text.charAt(i) == '\n') return i;
    }
    return -1;
  }

  private static int alignSurrogate(CharSequence text, int index, int floor) {
    if (index > floor && index < text.length() && Character.isLowSurrogate(text.charAt(index))) return index - 1;
    return index;
  }

  private static int prevGrapheme(CharSequence text, int end) {
    // Only scan a bounded window so huge texts stay O(1) per step.
    int windowStart = Math.max(0, end - 64);
    if (windowStart > 0 && Character.isLowSurrogate(text.charAt(windowStart))) windowStart--;
    Matcher matcher = CHARACTER.matcher(text.subSequence(windowStart, end));
    int last = 0;
    while (matcher.find()) last = matcher.start();
    return windowStart + last;
  }

  private static int nextGrapheme(CharSequence text, int start, int limit) {
    int windowEnd = Math.min(limit, start + 64);
    if (windowEnd < limit && Character.isLowSurrogate(text.charAt(windowEnd))) windowEnd++;
    Matcher matcher = CHARACTER.matcher(text.subSequence(start, windowEnd));
    return matcher.find() ? Math.min(limit, start + matcher.end()) : Math.min(limit, start + 1);
  }
}
