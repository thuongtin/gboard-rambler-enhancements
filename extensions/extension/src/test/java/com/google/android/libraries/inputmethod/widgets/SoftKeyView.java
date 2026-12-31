package com.google.android.libraries.inputmethod.widgets;

import android.content.Context;
import android.widget.FrameLayout;

/** Test stand-in for Gboard's key view, which the Backspace Scrubber recognizes by class name. */
public class SoftKeyView extends FrameLayout {
    public SoftKeyView(Context context) {
        super(context);
    }
}
