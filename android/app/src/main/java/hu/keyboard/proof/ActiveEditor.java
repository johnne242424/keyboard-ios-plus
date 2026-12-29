// SPDX-License-Identifier: GPL-3.0-only
package hu.keyboard.proof;

import android.inputmethodservice.InputMethodService;
import android.os.SystemClock;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.SuggestionSpan;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;
import hu.keyboard.proof.keyboard.CompositionSession;
import hu.keyboard.proof.keyboard.DeleteSelection;

/** The connection can disappear or change between keystrokes. Only keep the service across calls. */
final class ActiveEditor implements CompositionSession.Editor {
  private final InputMethodService owner;
  private boolean extractionFailed;

  ActiveEditor(InputMethodService owner) {
    this.owner = owner;
  }

  void open() {
    extractionFailed = false;
  }

  private InputConnection connection() {
    return owner.getCurrentInputConnection();
  }

  private boolean update(CharSequence value) {
    InputConnection target = connection();
    return target != null && target.setComposingText(value, 1);
  }

  @Override
  public boolean compose(String value) {
    return update(value);
  }

  @Override
  public boolean composePlain(String value) {
    // Providing the spans ourselves suppresses Android's default underline.
    return update(new SpannableString(value));
  }

  @Override
  public void finish() {
    InputConnection target = connection();
    if (target != null) target.finishComposingText();
  }

  @Override
  public void commit(String value) {
    InputConnection target = connection();
    if (target != null) target.commitText(value, 1);
  }

  @Override
  public void commit(String value, int... ranges) {
    InputConnection target = connection();
    if (target == null) return;
    SpannableString marked = new SpannableString(value);
    EditorInfo field = owner.getCurrentInputEditorInfo();
    int kind = InputType.TYPE_MASK_CLASS | InputType.TYPE_MASK_VARIATION;
    int browser = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
    // Web editors can retain the underline after the next word begins.
    if (field == null || (field.inputType & kind) != browser) {
      int flags = Spanned.SPAN_COMPOSING | Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
      for (int end = 1; end < ranges.length; end += 2) {
        SuggestionSpan underline =
            new SuggestionSpan(owner, null, new String[0], SuggestionSpan.FLAG_AUTO_CORRECTION, null);
        marked.setSpan(underline, ranges[end - 1], ranges[end], flags);
      }
    }
    target.commitText(marked, 1);
  }

  @Override
  public String before(int length) {
    InputConnection target = connection();
    return target == null ? "" : java.util.Objects.toString(target.getTextBeforeCursor(length, 0), "");
  }

  @Override
  public String after(int length) {
    InputConnection target = connection();
    return target == null ? "" : java.util.Objects.toString(target.getTextAfterCursor(length, 0), "");
  }

  @Override
  public boolean deleteBefore(int length) {
    return deleteAround(length, 0);
  }

  @Override
  public boolean deleteAround(int left, int right) {
    InputConnection target = connection();
    return target != null && target.deleteSurroundingText(left, right);
  }

  @Override
  public int cursor() {
    InputConnection target = connection();
    if (target == null) return -1;
    SurroundingText local = target.getSurroundingText(0, 0, 0);
    // An app may know where its text begins and yet have no cursor in it, which it tells as -1.
    if (local != null && local.getOffset() >= 0 && local.getSelectionEnd() >= 0)
      return local.getSelectionEnd() + local.getOffset();
    // Extracting the whole document can time out. Give it one chance per field after a failure.
    if (extractionFailed) return -1;
    ExtractedText document = target.getExtractedText(new ExtractedTextRequest(), 0);
    if (document == null) {
      extractionFailed = true;
      return -1;
    }
    if (document.selectionEnd < 0 || document.startOffset < 0) return -1;
    return document.selectionEnd + document.startOffset;
  }

  /** Text and selection bounds around the cursor, or null if the editor does not report offsets. */
  DeleteSelection.Target.Snapshot snapshot(int before, int after) {
    InputConnection target = connection();
    if (target == null) return null;
    SurroundingText local = target.getSurroundingText(before, after, 0);
    if (local != null
        && local.getOffset() >= 0
        && local.getSelectionStart() >= 0
        && local.getSelectionEnd() >= 0) {
      CharSequence text = local.getText();
      int start = Math.min(local.getSelectionStart(), local.getSelectionEnd());
      int end = Math.max(local.getSelectionStart(), local.getSelectionEnd());
      if (text != null && end <= text.length()) {
        return new DeleteSelection.Target.Snapshot(text.toString(), local.getOffset(), start, end);
      }
    }
    if (extractionFailed) return null;
    ExtractedText document = target.getExtractedText(new ExtractedTextRequest(), 0);
    if (document == null) {
      extractionFailed = true;
      return null;
    }
    if (document.text == null
        || document.startOffset < 0
        || document.selectionStart < 0
        || document.selectionEnd < 0) return null;
    int start = Math.min(document.selectionStart, document.selectionEnd);
    int end = Math.max(document.selectionStart, document.selectionEnd);
    if (end > document.text.length()) return null;
    return new DeleteSelection.Target.Snapshot(document.text.toString(), document.startOffset, start, end);
  }

  boolean setSelection(int start, int end) {
    InputConnection target = connection();
    return target != null && target.setSelection(start, end);
  }

  /** Sends a shifted arrow key so multiline EditTexts extend or shrink selection across visual wrapped lines. */
  void sendShiftKey(int keyCode) {
    InputConnection target = connection();
    if (target == null) return;
    long now = SystemClock.uptimeMillis();
    int flags = KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE;
    int shift = KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
    target.sendKeyEvent(
        new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, shift,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags));
    target.sendKeyEvent(
        new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, shift,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags));
    target.sendKeyEvent(
        new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, shift,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags));
    target.sendKeyEvent(
        new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags));
  }

  void clearShiftMeta() {
    InputConnection target = connection();
    if (target != null) target.clearMetaKeyStates(KeyEvent.META_SHIFT_ON);
  }

  void sendKey(int keyCode) {
    InputConnection target = connection();
    if (target == null) return;
    long now = SystemClock.uptimeMillis();
    int flags = KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE;
    target.sendKeyEvent(
        new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags));
    target.sendKeyEvent(
        new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags));
  }

  @Override
  public boolean hasSelection() {
    InputConnection target = connection();
    if (target == null) return false;
    CharSequence selection = target.getSelectedText(0);
    return selection != null && selection.length() != 0;
  }

  @Override
  public boolean follows(String expected) {
    InputConnection target = connection();
    if (target == null) return false;
    SurroundingText local = target.getSurroundingText(expected.length(), 0, 0);
    if (local == null) return CompositionSession.Editor.super.follows(expected);
    int cursor = local.getSelectionEnd();
    if (local.getSelectionStart() != cursor || cursor < 0 || cursor > local.getText().length()) return false;
    String actual = local.getText().subSequence(0, cursor).toString();
    return CompositionSession.same(actual, expected);
  }

  @Override
  public void beginBatch() {
    InputConnection target = connection();
    if (target != null) target.beginBatchEdit();
  }

  @Override
  public void endBatch() {
    InputConnection target = connection();
    if (target != null) target.endBatchEdit();
  }
}
