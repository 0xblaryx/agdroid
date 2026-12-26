/*
 * Modified by the agdroid authors (2026) from Termux terminal-emulator v0.118.3 (Apache License 2.0):
 * writeReply separates emulator VT query replies (DSR/CPR/DA/OSC) from user input.
 */
package com.termux.terminal;

import java.nio.charset.StandardCharsets;

/** A client which receives callbacks from events triggered by feeding input to a {@link TerminalEmulator}. */
public abstract class TerminalOutput {

    /** Write a string using the UTF-8 encoding to the terminal client. */
    public final void write(String data) {
        if (data == null) return;
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        write(bytes, 0, bytes.length);
    }

    /** Write bytes to the terminal client. */
    public abstract void write(byte[] data, int offset, int count);

    /** Write an emulator-generated VT reply (DSR/CPR/DA/etc.) separate from user input. */
    public final void writeReply(String data) {
        if (data == null) return;
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        writeReply(bytes, 0, bytes.length);
    }

    /** Write emulator-generated VT reply bytes separate from user input. */
    public void writeReply(byte[] data, int offset, int count) {
        write(data, offset, count);
    }

    /** Notify the terminal client that the terminal title has changed. */
    public abstract void titleChanged(String oldTitle, String newTitle);

    /** Notify the terminal client that text should be copied to clipboard. */
    public abstract void onCopyTextToClipboard(String text);

    /** Notify the terminal client that text should be pasted from clipboard. */
    public abstract void onPasteTextFromClipboard();

    /** Notify the terminal client that a bell character (ASCII 7, bell, BEL, \a, ^G)) has been received. */
    public abstract void onBell();

    public abstract void onColorsChanged();

}
