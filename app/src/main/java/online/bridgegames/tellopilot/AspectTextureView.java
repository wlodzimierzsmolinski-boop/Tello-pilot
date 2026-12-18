package online.bridgegames.tellopilot;

import android.content.Context;
import android.util.AttributeSet;
import android.view.TextureView;

/** Podgląd kamery z zachowaniem proporcji obrazu Tello (4:3). */
public class AspectTextureView extends TextureView {

    public AspectTextureView(Context c) { super(c); }

    public AspectTextureView(Context c, AttributeSet a) { super(c, a); }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = MeasureSpec.getSize(heightSpec);
        if (w * 3 > h * 4) {
            w = h * 4 / 3;
        } else {
            h = w * 3 / 4;
        }
        setMeasuredDimension(w, h);
    }
}
