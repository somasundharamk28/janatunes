package com.somasundharam.janatunes;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import com.getcapacitor.CapacitorWebView;

/**
 * The app's WebView (see res/layout/capacitor_bridge_layout_main.xml). Chromium pauses media when
 * its window is hidden, i.e. when the screen locks or another app opens. Reporting the window as
 * always visible keeps the music playing in the background.
 */
public class BackgroundWebView extends CapacitorWebView {

    public BackgroundWebView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(View.VISIBLE);
    }
}
