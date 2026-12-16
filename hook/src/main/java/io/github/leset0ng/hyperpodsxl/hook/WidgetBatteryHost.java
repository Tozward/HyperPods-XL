package io.github.leset0ng.hyperpodsxl.hook;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import io.github.leset0ng.hyperpodsxl.protocol.Reading;
import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryLayout;
import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryPart;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * The security center battery widget only counts a headset the system reports as connected.
 * While none is, its headset slot shows the bound AirPods from the hub's readings, which the case
 * advertisements keep live with the lid closed and without the app.
 *
 * Besides the ROM's own columns, the widget manifest patched by the launcher hook reads the
 * {@code hp*} columns: the AirPods laid out for 3, 2 and 1 free rings, already merged or split by
 * {@link WidgetBatteryLayout}. Absent parts are -1.
 */
final class WidgetBatteryHost {
    private static final String PROVIDER = "com.miui.securitycenter.WidgetProvider";
    private static final String QUERY = "getWearableAndHeadSetData";
    private static final String COLUMN = "headsetBattery";
    /** (type, level, charging) triples for each free-ring count, 3+2+1 parts. */
    private static final int[] SLOTS = {3, 2, 1};
    private static final String[] EXTRA = extraColumns();

    static void install(HyperPodsModule module, ClassLoader loader, HubReader hub) throws Exception {
        Class<?> provider = Class.forName(PROVIDER, false, loader);
        Method query = provider.getDeclaredMethod("query", Uri.class, String[].class, String.class, String[].class, String.class);
        module.hook(query).intercept(chain -> {
            Object result = chain.proceed();
            if (!ReloadLifecycle.isActive() || !(result instanceof Cursor)) return result;
            try {
                Uri uri = (Uri) chain.getArg(0);
                if (uri == null || !QUERY.equals(uri.getLastPathSegment())) return result;
                // The widget asks right after the hub's refresh broadcast; read the hub now rather
                // than race its change notice.
                hub.pull();
                return withHeadset((Cursor) result, hub);
            } catch (Exception | LinkageError error) {
                DiagnosticLog.w("HyperPods-XL", "Widget headset battery skipped", error);
            }
            return result;
        });
        DiagnosticLog.i("HyperPods-XL", "Widget headset battery ready");
    }

    private static Cursor withHeadset(Cursor cursor, HubReader hub) {
        HubBundles.State state = hub.state();
        int level = state.address.isEmpty() ? -1 : WidgetDriver.headsetLevel(state.readings);
        int column = cursor.getColumnIndex(COLUMN);
        boolean replace = level >= 0 && level <= 100 && column >= 0 && cursor.moveToFirst() && cursor.getInt(column) < 0;
        if (!replace) {
            cursor.moveToPosition(-1);
            return cursor;
        }
        String[] names = cursor.getColumnNames();
        int base = names.length;
        String[] all = new String[base + EXTRA.length];
        System.arraycopy(names, 0, all, 0, base);
        System.arraycopy(EXTRA, 0, all, base, EXTRA.length);
        Object[] row = new Object[all.length];
        for (int i = 0; i < base; i++) row[i] = i == column ? Integer.valueOf(level) : value(cursor, i);
        fillLayout(row, base, state);
        MatrixCursor copy = new MatrixCursor(all, 1);
        copy.addRow(row);
        cursor.close();
        return copy;
    }

    /** Lays the AirPods out for every free-ring count into the hp* columns. */
    private static void fillLayout(Object[] row, int offset, HubBundles.State state) {
        Map<Integer, Reading> readings = state.readings;
        boolean pro = HeadsetModels.of(state.control.model, state.product) == HeadsetModels.AIRPODS_PRO_3;
        int left = level(readings, 4), right = level(readings, 2), box = level(readings, 8);
        int charging = (charging(readings, 4) ? 1 : 0) | (charging(readings, 2) ? 2 : 0) | (charging(readings, 8) ? 4 : 0);
        int index = offset;
        for (int slots : SLOTS) {
            List<WidgetBatteryPart> parts = WidgetBatteryLayout.select(slots, left, right, box, charging, pro);
            for (int i = 0; i < slots; i++) {
                WidgetBatteryPart part = i < parts.size() ? parts.get(i) : null;
                row[index++] = Integer.valueOf(part == null ? -1 : part.getType());
                row[index++] = Integer.valueOf(part == null ? -1 : part.getLevel());
                row[index++] = Integer.valueOf(part != null && part.getCharging() ? 1 : 0);
            }
        }
    }

    private static String[] extraColumns() {
        int total = 0;
        for (int slots : SLOTS) total += slots;
        String[] names = new String[total * 3];
        int index = 0;
        for (int slots : SLOTS) for (int i = 0; i < slots; i++) {
            names[index++] = "hp" + slots + "_" + i + "t";
            names[index++] = "hp" + slots + "_" + i + "l";
            names[index++] = "hp" + slots + "_" + i + "c";
        }
        return names;
    }

    private static int level(Map<Integer, Reading> readings, int component) {
        Reading reading = readings.get(component);
        Integer level = reading == null ? null : reading.getLevel();
        return level != null && level >= 0 && level <= 100 ? level : -1;
    }

    private static boolean charging(Map<Integer, Reading> readings, int component) {
        Reading reading = readings.get(component);
        return reading != null && reading.getLevel() != null && reading.getCharging();
    }

    private static Object value(Cursor cursor, int index) {
        switch (cursor.getType(index)) {
            case Cursor.FIELD_TYPE_INTEGER: return cursor.getLong(index);
            case Cursor.FIELD_TYPE_FLOAT: return cursor.getDouble(index);
            case Cursor.FIELD_TYPE_STRING: return cursor.getString(index);
            case Cursor.FIELD_TYPE_BLOB: return cursor.getBlob(index);
            default: return null;
        }
    }
}
