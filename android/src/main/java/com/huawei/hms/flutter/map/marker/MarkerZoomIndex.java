package com.huawei.hms.flutter.map.marker;

import com.huawei.hms.maps.model.LatLng;
import com.huawei.hms.maps.model.LatLngBounds;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Index only opted-in markers by minimum zoom and geographic cells. */
final class MarkerZoomIndex {
    interface Listener { void changed(String id, boolean visible); }
    // Roughly one kilometre per cell at the equator. Keep one extra cell around the view.
    private static final int CELLS_PER_DEGREE = 100;
    private static final int ROWS = 180 * CELLS_PER_DEGREE;
    private static final int COLUMNS = 360 * CELLS_PER_DEGREE;
    private final TreeMap<Double, Map<Integer, Set<String>>> groups = new TreeMap<>();
    private Set<String> shown = new HashSet<>();
    private Set<String> candidates = new HashSet<>();
    private double zoom;
    private int south, north = ROWS, west, width = COLUMNS;

    private static int row(double latitude) { return (int) Math.floor((latitude + 90) * CELLS_PER_DEGREE); }
    private static int column(double longitude) {
        return (int) Math.floor((longitude + 180) * CELLS_PER_DEGREE) % COLUMNS;
    }
    private static int key(LatLng p) { return row(p.latitude) * COLUMNS + column(p.longitude); }

    boolean isEmpty() { return groups.isEmpty(); }
    boolean isShown(String id) { return shown.contains(id); }

    private boolean contains(int cell) {
        int r = cell / COLUMNS;
        int offset = (cell % COLUMNS - west + COLUMNS) % COLUMNS;
        return r >= south && r <= north && offset < width;
    }

    boolean eligible(Double level, LatLng position) {
        return level == null || (level <= zoom && contains(key(position)));
    }

    void insert(String id, double level, LatLng position) {
        groups.computeIfAbsent(level, ignored -> new HashMap<>())
                .computeIfAbsent(key(position), ignored -> new HashSet<>()).add(id);
        if (eligible(level, position)) shown.add(id);
    }

    void remove(String id, double level, LatLng position) {
        shown.remove(id);
        Map<Integer, Set<String>> grid = groups.get(level);
        if (grid == null) return;
        int cell = key(position);
        Set<String> ids = grid.get(cell);
        if (ids == null) return;
        ids.remove(id);
        if (ids.isEmpty()) grid.remove(cell);
        if (grid.isEmpty()) groups.remove(level);
    }

    void move(double value, LatLngBounds bounds, Listener listener) {
        if (Double.isNaN(value) || Double.isInfinite(value) || bounds == null) return;
        // Keep a one-cell margin to include large icons near an edge and wrap across the date line.
        int s = Math.max(0, row(bounds.southwest.latitude) - 1);
        int n = Math.min(ROWS, row(bounds.northeast.latitude) + 1);
        int start = column(bounds.southwest.longitude), end = column(bounds.northeast.longitude);
        int w = (start - 1 + COLUMNS) % COLUMNS;
        int span = Math.min(COLUMNS, (end - start + COLUMNS) % COLUMNS + 3);
        if (bounds.northeast.longitude - bounds.southwest.longitude >= 360.0 - 2.0 / CELLS_PER_DEGREE) span = COLUMNS;
        double previousZoom = zoom;
        zoom = value;
        if (s == south && n == north && w == west && span == width) {
            // 视野网格未变化时，只遍历本次实际跨过的缩放分组。
            if (Objects.equals(groups.floorKey(value), groups.floorKey(previousZoom))) return;
            boolean show = value > previousZoom;
            double low = Math.min(previousZoom, value), high = Math.max(previousZoom, value);
            for (Map<Integer, Set<String>> grid : groups.subMap(low, false, high, true).values()) {
                for (Map.Entry<Integer, Set<String>> cell : grid.entrySet()) {
                    if (!contains(cell.getKey())) continue;
                    for (String id : cell.getValue()) {
                        if (show ? shown.add(id) : shown.remove(id)) listener.changed(id, show);
                    }
                }
            }
            return;
        }
        south = s; north = n; west = w; width = span;

        candidates.clear();
        for (Map<Integer, Set<String>> grid : groups.headMap(zoom, true).values()) {
            // At city scale, visit only nearby cells. At world scale, visit only occupied cells.
            if ((north - south + 1) * width < grid.size()) {
                for (int r = south; r <= north; r++) {
                    for (int i = 0; i < width; i++) {
                        Set<String> ids = grid.get(r * COLUMNS + (west + i) % COLUMNS);
                        if (ids != null) candidates.addAll(ids);
                    }
                }
            } else {
                for (Map.Entry<Integer, Set<String>> cell : grid.entrySet()) {
                    if (contains(cell.getKey())) candidates.addAll(cell.getValue());
                }
            }
        }
        for (String id : shown) if (!candidates.contains(id)) listener.changed(id, false);
        for (String id : candidates) if (!shown.contains(id)) listener.changed(id, true);
        Set<String> previous = shown;
        shown = candidates;
        candidates = previous;
    }
}
