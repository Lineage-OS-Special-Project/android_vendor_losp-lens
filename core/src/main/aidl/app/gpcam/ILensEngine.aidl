package app.gpcam;

import android.graphics.Bitmap;
import android.os.Bundle;

/** LOSP Lens Engine: heavy processing in its own app, so the camera app stays small. */
interface ILensEngine {
    int version();

    /** Loads the models ahead of the first shot. */
    void warm();

    /**
     * Portrait blur. rotation = how the bitmap is turned from upright; subjectRect is normalized
     * (sensor orientation); tap is {x, y} or null. Returns "bitmap" (the result) and "info" (a log line).
     */
    Bundle portrait(in Bitmap bmp, int rotation, in float[] subjectRect, int subjectKind, in float[] tap, float strength);
}
