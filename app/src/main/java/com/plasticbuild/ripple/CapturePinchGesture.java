package com.plasticbuild.ripple;

import android.view.MotionEvent;

/** A second pointer cancels selection and owns the stream until every pointer is lifted. */
public final class CapturePinchGesture {
    private boolean ownsStream;
    private boolean interrupted;
    private int firstId = -1, secondId = -1;
    private float previousX, previousY, previousSpan;
    public boolean onTouchEvent(MotionEvent event, CaptureZoomTransform transform, Runnable cancelSelection, Runnable changed) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) { ownsStream = false; interrupted = false; firstId = secondId = -1; }
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
            boolean consumed = ownsStream; ownsStream = false; interrupted = false; firstId = secondId = -1; return consumed;
        }
        if (interrupted) return true;
        int excluded = action == MotionEvent.ACTION_POINTER_UP ? event.getActionIndex() : -1;
        int first = -1, second = -1, count = 0;
        for (int i = 0; i < event.getPointerCount(); i++) if (i != excluded) {
            if (first < 0) first = i; else if (second < 0) second = i;
            count++;
        }
        if (count >= 2) {
            if (!ownsStream) { ownsStream = true; cancelSelection.run(); }
            float x = (event.getX(first) + event.getX(second)) / 2f;
            float y = (event.getY(first) + event.getY(second)) / 2f;
            float span = (float)Math.hypot(event.getX(second) - event.getX(first), event.getY(second) - event.getY(first));
            int a = event.getPointerId(first), b = event.getPointerId(second);
            // Pointer replacement rebases; it must never create a jump or a huge zoom.
            if (action == MotionEvent.ACTION_MOVE && firstId == a && secondId == b && previousSpan >= 1f && span >= 1f &&
                transform.gesture(previousX, previousY, x, y, span / previousSpan)) changed.run();
            firstId = a; secondId = b; previousX = x; previousY = y; previousSpan = span;
        } else { firstId = secondId = -1; }
        return ownsStream;
    }
    /** Resize/relocation invalidates current coordinates; old fingers cannot finish a selection. */
    public void interrupt() { ownsStream = true; interrupted = true; firstId = secondId = -1; }
    public void cancel() { ownsStream = false; interrupted = false; firstId = secondId = -1; }
}
