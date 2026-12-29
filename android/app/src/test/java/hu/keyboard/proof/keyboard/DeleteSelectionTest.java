// SPDX-License-Identifier: GPL-3.0-only
package hu.keyboard.proof.keyboard;

import static org.junit.Assert.*;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Character/line boundary math and gesture state machine for dragging from Backspace to highlight and delete text. */
public final class DeleteSelectionTest {
  /** Verifies that stepping left from end to 0 and right from 0 to end visit the exact same grapheme boundaries. */
  private static void assertCharStops(String text, int... stops) {
    int pos = text.length();
    for (int i = stops.length - 1; i >= 0; i--) {
      pos = DeleteSelection.stepCharLeft(text, pos);
      assertEquals("left step to index " + i + " in \"" + text + "\"", stops[i], pos);
    }
    assertEquals(0, DeleteSelection.stepCharLeft(text, 0));

    pos = 0;
    for (int i = 1; i < stops.length; i++) {
      pos = DeleteSelection.stepCharRight(text, pos, text.length());
      assertEquals("right step to index " + i + " in \"" + text + "\"", stops[i], pos);
    }
    pos = DeleteSelection.stepCharRight(text, pos, text.length());
    assertEquals("final right step in \"" + text + "\"", text.length(), pos);
  }

  @Test
  public void charStepsAreSymmetricAcrossVietnameseEmojiAndAscii() {
    assertCharStops("chào", 0, 1, 2, 3);
    String family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66";
    assertCharStops("a" + family + "b", 0, 1, 1 + family.length());
    String flag = "\uD83C\uDDFB\uD83C\uDDF3";
    assertCharStops("vn " + flag, 0, 1, 2, 3);
  }

  @Test
  public void nfdVietnameseAccentedLettersStepAsWholeCharacters() {
    String nfd = Normalizer.normalize("tiếng", Normalizer.Form.NFD);
    int g = DeleteSelection.stepCharLeft(nfd, nfd.length());
    int n = DeleteSelection.stepCharLeft(nfd, g);
    int eHatAcute = DeleteSelection.stepCharLeft(nfd, n);
    assertEquals("ế", Normalizer.normalize(nfd.substring(eHatAcute, n), Normalizer.Form.NFC));
    assertEquals(n, DeleteSelection.stepCharRight(nfd, eHatAcute, nfd.length()));
    assertEquals(g, DeleteSelection.stepCharRight(nfd, n, nfd.length()));
    assertEquals(nfd.length(), DeleteSelection.stepCharRight(nfd, g, nfd.length()));
  }

  @Test
  public void lineStepsPreserveDesiredColumnAndClampAtBounds() {
    String text = "first line\nhi\nthird line";
    int endOfThird = text.length();
    int desired = 10;
    int up1 = DeleteSelection.stepLineUp(text, endOfThird, desired);
    assertEquals("lands at end of short middle line", 13, up1);
    int up2 = DeleteSelection.stepLineUp(text, up1, desired);
    assertEquals("restores desired column on first line", 10, up2);
    assertEquals("clamps to start on first line", 0, DeleteSelection.stepLineUp(text, up2, desired));

    int down1 = DeleteSelection.stepLineDown(text, up2, endOfThird, desired);
    assertEquals(13, down1);
    int down2 = DeleteSelection.stepLineDown(text, down1, endOfThird, desired);
    assertEquals(endOfThird, down2);
    assertEquals(endOfThird, DeleteSelection.stepLineDown(text, down2, endOfThird, desired));
  }

  /** Simulated editor supporting EditText backward selection, normalizing selection, or offset-less fallback. */
  private static final class FakeTarget implements DeleteSelection.Target {
    final StringBuilder buffer;
    int selStart;
    int selEnd;
    boolean multiline = true;
    boolean normalizeSelection;
    boolean reportOffsets = true;
    int desiredCol = -1;
    final List<String> events = new ArrayList<>();
    DeleteSelection listener;

    FakeTarget(String initial, int cursor) {
      this.buffer = new StringBuilder(initial);
      this.selStart = this.selEnd = cursor;
    }

    FakeTarget(String initial, int start, int end) {
      this.buffer = new StringBuilder(initial);
      this.selStart = start;
      this.selEnd = end;
    }

    String selectedText() {
      int lo = Math.min(selStart, selEnd), hi = Math.max(selStart, selEnd);
      return buffer.substring(lo, hi);
    }

    @Override
    public Snapshot snapshot(int before, int after) {
      if (!reportOffsets) return null;
      int lo = Math.min(selStart, selEnd), hi = Math.max(selStart, selEnd);
      int from = Math.max(0, lo - before);
      int to = Math.min(buffer.length(), hi + after);
      return new Snapshot(buffer.substring(from, to), from, lo - from, hi - from);
    }

    @Override
    public String before(int length) {
      int lo = Math.min(selStart, selEnd);
      return buffer.substring(Math.max(0, lo - length), lo);
    }

    @Override
    public boolean hasSelection() {
      return selStart != selEnd;
    }

    @Override
    public boolean setSelection(int anchor, int focus) {
      events.add("sel:" + anchor + "," + focus);
      desiredCol = -1;
      if (normalizeSelection && anchor > focus) {
        selStart = focus;
        selEnd = anchor;
      } else {
        selStart = anchor;
        selEnd = focus;
      }
      if (listener != null) listener.selectionUpdated(selStart, selEnd);
      return true;
    }

    @Override
    public void extendByKey(DeleteSelection.Direction direction) {
      events.add("key:" + direction);
      switch (direction) {
        case LEFT -> {
          desiredCol = -1;
          if (selEnd > 0) selEnd = DeleteSelection.stepCharLeft(buffer, selEnd);
        }
        case RIGHT -> {
          desiredCol = -1;
          if (selEnd < buffer.length()) selEnd = DeleteSelection.stepCharRight(buffer, selEnd, buffer.length());
        }
        case UP -> {
          if (desiredCol < 0) {
            int lineStart = buffer.lastIndexOf("\n", Math.max(0, selEnd - 1)) + 1;
            desiredCol = selEnd == 0 ? 0 : (selEnd - (buffer.charAt(Math.max(0, selEnd - 1)) == '\n' ? selEnd : lineStart));
          }
          selEnd = DeleteSelection.stepLineUp(buffer, selEnd, desiredCol);
        }
        case DOWN -> {
          if (desiredCol < 0) {
            int lineStart = buffer.lastIndexOf("\n", Math.max(0, selEnd - 1)) + 1;
            desiredCol = selEnd - lineStart;
          }
          selEnd = DeleteSelection.stepLineDown(buffer, selEnd, buffer.length(), desiredCol);
        }
      }
      if (listener != null) listener.selectionUpdated(selStart, selEnd);
    }

    @Override
    public void collapseRight() {
      events.add("collapseRight");
      int hi = Math.max(selStart, selEnd);
      selStart = selEnd = hi;
    }

    @Override
    public void deleteSelected() {
      events.add("delete");
      int lo = Math.min(selStart, selEnd), hi = Math.max(selStart, selEnd);
      buffer.delete(lo, hi);
      selStart = selEnd = lo;
    }

    @Override
    public boolean multiline() {
      return multiline;
    }
  }

  @Test
  public void dragLeftHighlightsCharactersPreciselyAndCommitDeletesWholeBlock() {
    FakeTarget target = new FakeTarget("xin chào mọi người", 18);
    DeleteSelection selection = new DeleteSelection(target);
    target.listener = selection;

    selection.start();
    assertTrue(selection.step(-1, 0));
    assertEquals("i", target.selectedText());
    assertTrue(selection.step(-4, 0));
    assertEquals("người", target.selectedText());
    assertTrue(selection.step(-4, 0));
    assertEquals("mọi người", target.selectedText());
    assertTrue(selection.step(2, 0));
    assertEquals("i người", target.selectedText());
    assertTrue(selection.commit());
    assertEquals("xin chào mọ", target.buffer.toString());
    assertFalse(selection.active());
  }

  @Test
  public void draggingBackRightToAnchorCancelsWithoutDeletingAndNeverCrossesCursor() {
    FakeTarget target = new FakeTarget("xin chào mọi người", 9); // cursor after "xin chào "
    DeleteSelection selection = new DeleteSelection(target);
    target.listener = selection;

    selection.start();
    assertTrue(selection.step(-3, 0));
    assertEquals("ào ", target.selectedText());
    assertTrue(selection.step(6, 0)); // overshoot right past anchor
    assertEquals("", target.selectedText());
    assertEquals(9, target.selStart);
    assertEquals(9, target.selEnd);
    assertFalse("nothing deleted when shrunk back to anchor", selection.commit());
    assertEquals("xin chào mọi người", target.buffer.toString());
  }

  @Test
  public void cancelRestoresPriorSelectionWithoutDeleting() {
    FakeTarget target = new FakeTarget("one two three four", 8, 13); // "three" pre-selected
    DeleteSelection selection = new DeleteSelection(target);
    target.listener = selection;

    selection.start();
    assertTrue(selection.step(-4, 0));
    assertEquals("two three", target.selectedText());
    selection.cancel();
    assertEquals("one two three four", target.buffer.toString());
    assertEquals(8, target.selStart);
    assertEquals(13, target.selEnd);
  }

  @Test
  public void multilineVerticalDragSelectsLinesAndFineTunesByCharacter() {
    FakeTarget target = new FakeTarget("one two\nthree four\nfive six", 27);
    DeleteSelection selection = new DeleteSelection(target);
    target.listener = selection;

    selection.start();
    assertTrue(selection.step(0, -1));
    assertEquals("ur\nfive six", target.selectedText());
    assertTrue(selection.step(-2, 0));
    assertEquals("four\nfive six", target.selectedText());
    assertTrue(selection.step(0, -1));
    assertTrue(selection.step(0, -1)); // reaches offset 0
    assertEquals("one two\nthree four\nfive six", target.selectedText());
    assertFalse("must not send DPAD_UP at offset 0", selection.step(0, -1));

    assertTrue(selection.commit());
    assertEquals("", target.buffer.toString());
  }

  @Test
  public void downwardOvershootPastAnchorInMiddleOfTextIsClamped() {
    FakeTarget target = new FakeTarget("line one long\nmid tail", 17); // cursor after "mid"
    DeleteSelection selection = new DeleteSelection(target);
    target.listener = selection;

    selection.start();
    assertTrue(selection.step(0, -1)); // moves to line 1 col 3 ("line one long" -> offset 3)
    assertTrue(selection.step(2, 0)); // moves right on line 1 to offset 5 (past col 3!)
    assertTrue(selection.step(0, 1)); // DPAD_DOWN lands at line 2 col 5 (> anchor 17!) -> clamped to 17!
    assertEquals("", target.selectedText());
    assertEquals(17, target.selStart);
    assertEquals(17, target.selEnd);
    assertFalse(selection.commit());
    assertEquals("line one long\nmid tail", target.buffer.toString());
  }

  @Test
  public void normalizingEditorFallsBackToExplicitLineSelection() {
    FakeTarget target = new FakeTarget("dòng một\ndòng hai\ndòng ba", 25);
    target.normalizeSelection = true;
    DeleteSelection selection = new DeleteSelection(target);
    target.listener = selection;

    selection.start();
    assertTrue(selection.step(-2, 0)); // triggers backward selection check -> detects normalization
    assertEquals("ba", target.selectedText());
    assertTrue(selection.step(0, -1)); // uses stepLineUp via setSelection, not Shift+DPAD_UP
    assertFalse("must not send Shift+DPAD_UP after detecting normalization", target.events.contains("key:UP"));
    assertEquals("hai\ndòng ba", target.selectedText());
    assertTrue(selection.step(0, 1));
    assertEquals("ba", target.selectedText());
    assertTrue(selection.commit());
    assertEquals("dòng một\ndòng hai\ndòng ", target.buffer.toString());
  }

  @Test
  public void singleLineEditorIgnoresVerticalDrag() {
    FakeTarget target = new FakeTarget("hello world", 11);
    target.multiline = false;
    DeleteSelection selection = new DeleteSelection(target);
    target.listener = selection;

    selection.start();
    assertFalse(selection.step(0, -1));
    assertEquals("", target.selectedText());
    assertFalse(selection.commit());
    assertEquals("hello world", target.buffer.toString());
  }

  @Test
  public void fallbackEditorWithoutOffsetsStillSelectsShrinksCancelsAndDeletes() {
    FakeTarget target = new FakeTarget("xin chào bạn", 12);
    target.reportOffsets = false;
    DeleteSelection selection = new DeleteSelection(target);

    selection.start();
    assertTrue(selection.step(-3, 0));
    assertEquals("bạn", target.selectedText());
    assertTrue(selection.step(-5, 0));
    assertEquals("chào bạn", target.selectedText());
    assertTrue(selection.step(5, 0));
    assertEquals("bạn", target.selectedText());
    selection.cancel();
    assertEquals("", target.selectedText());
    assertEquals("xin chào bạn", target.buffer.toString());

    selection.start();
    assertTrue(selection.step(-8, 0));
    assertTrue(selection.commit());
    assertEquals("xin ", target.buffer.toString());
  }
}
