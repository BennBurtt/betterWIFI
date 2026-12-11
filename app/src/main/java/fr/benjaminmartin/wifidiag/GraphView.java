package fr.benjaminmartin.wifidiag;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.ToDoubleFunction;

/** Graphique des 120 dernières mesures : signal en haut, latences en bas, échecs en fond coloré. */
final class GraphView extends View {
    static final int N = 120;

    private List<Sample> data = Collections.emptyList();
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint();
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint();
    private final Path path = new Path();
    private final float d;

    GraphView(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.8f * d);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        label.setColor(MainActivity.SUB);
        label.setTextSize(10 * d);
        grid.setColor(0x26FFFFFF);
        grid.setStrokeWidth(Math.max(1f, 0.6f * d));
    }

    void setData(List<Sample> all) {
        int from = Math.max(0, all.size() - N);
        data = new ArrayList<>(all.subList(from, all.size()));
        invalidate();
    }

    private static float ySig(double v, float top, float bot) {
        double c = Math.max(-95, Math.min(-35, v));
        return (float) (top + (bot - top) * (-35 - c) / 60.0);
    }

    private static float yLat(double ms, float top, float bot) {
        double c = Math.max(0.5, Math.min(2000, ms));
        return (float) (bot - (bot - top) * Math.log10(c / 0.5) / Math.log10(4000));
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        float left = 30 * d, right = w - 2 * d, lab = 14 * d;
        float t1 = lab, b1 = t1 + (h - 2 * lab) * 0.42f;
        float t2 = b1 + lab + 2 * d, b2 = h - d;

        label.setTextAlign(Paint.Align.LEFT);
        cv.drawText("Signal (dBm)", left, t1 - 4 * d, label);
        cv.drawText("Latence (ms)", left, t2 - 4 * d, label);
        label.setTextAlign(Paint.Align.RIGHT);
        for (int v : new int[]{-40, -60, -80}) {
            float y = ySig(v, t1, b1);
            cv.drawLine(left, y, right, y, grid);
            cv.drawText(String.valueOf(v), left - 4 * d, y + 3.5f * d, label);
        }
        for (int v : new int[]{1, 10, 100, 1000}) {
            float y = yLat(v, t2, b2);
            cv.drawLine(left, y, right, y, grid);
            cv.drawText(String.valueOf(v), left - 4 * d, y + 3.5f * d, label);
        }

        int m = data.size();
        if (m == 0) return;
        float step = (right - left) / (N - 1);
        float x0 = right - (m - 1) * step;

        for (int i = 0; i < m; i++) {
            Sample s = data.get(i);
            int col = 0;
            if (!s.connected) col = 0x40AAAAAA;
            else if (s.gw == -1) col = 0x70EF5350;
            else if (s.net == -1) col = 0x70F2A93B;
            else if (s.http == -1 || s.dnsBox == -1) col = 0x70B388FF;
            if (col != 0) {
                float x = x0 + i * step;
                fill.setColor(col);
                cv.drawRect(Math.max(left, x - step / 2), t1, x + step / 2, b2, fill);
            }
        }

        series(cv, x0, step, s -> s.connected ? Analyzer.rssiOf(s) : Double.NaN, true, t1, b1, MainActivity.GOOD);
        series(cv, x0, step, s -> s.net >= 0 ? s.net : Double.NaN, false, t2, b2, MainActivity.YELLOW);
        series(cv, x0, step, s -> s.gw >= 0 ? s.gw : Double.NaN, false, t2, b2, MainActivity.BLUE);
    }

    private void series(Canvas cv, float x0, float step, ToDoubleFunction<Sample> f, boolean signal,
                        float top, float bot, int color) {
        path.reset();
        boolean pen = false;
        for (int i = 0; i < data.size(); i++) {
            double v = f.applyAsDouble(data.get(i));
            if (Double.isNaN(v)) {
                pen = false;
                continue;
            }
            float x = x0 + i * step;
            float y = signal ? ySig(v, top, bot) : yLat(v, top, bot);
            if (!pen) {
                path.moveTo(x, y);
                path.lineTo(x + 0.01f, y);
                pen = true;
            } else {
                path.lineTo(x, y);
            }
        }
        stroke.setColor(color);
        cv.drawPath(path, stroke);
    }
}
