package com.somasundharam.janatunes;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import com.getcapacitor.CapacitorWebView;

/**
 * The app's WebView (see res/layout/capacitor_bridge_layout_main.xml). The page owns the queue and
 * starts the next song when one ends, also with the screen locked. Chromium slows down pages in hidden
 * windows; reporting the window as always visible keeps the page responsive in the background.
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
