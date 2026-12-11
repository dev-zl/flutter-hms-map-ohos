package com.huawei.hms.flutter.map.map;

import com.huawei.hms.maps.model.LatLng;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Immutable after construction. Shared between the background loader and the UI thread. */
final class NewMassPointIndex {
    private static final int LEAF_CAPACITY = 4;
    private static final int MAX_DEPTH = 29;
    private static final double MERCATOR_LIMIT = 85.0511287798066;
    private final Node root = new Node();
    // The channel owns this primitive buffer exclusively. Replace lat/lng with world x/y in place.
    private final double[] points;
    private final int[] next;
    private final double[] verticalOffsets;
    final Map<LatLng, Float> groundOffsets;

    private static final class Node {
        int first = -1;
        int head = -1;
        int size;
        double maxRadius;
        Node[] children;
    }

    NewMassPointIndex(double[] values, NewMassPointIndex previous, double verticalOffset) {
        if (values.length % 4 != 0 || !(verticalOffset >= 0 && verticalOffset <= Float.MAX_VALUE / 2)) {
            throw new IllegalArgumentException("Invalid points or verticalOffset");
        }
        int oldSize = previous == null ? 0 : previous.next.length;
        points = oldSize == 0 ? values : Arrays.copyOf(previous.points, oldSize * 4 + values.length);
        if (oldSize != 0) System.arraycopy(values, 0, points, oldSize * 4, values.length);
        next = new int[points.length / 4];
        if (previous != null && previous.verticalOffsets != null) {
            verticalOffsets = Arrays.copyOf(previous.verticalOffsets, next.length);
        } else {
            verticalOffsets = verticalOffset > 0 ? new double[next.length] : null;
        }
        Map<LatLng, Float> offsets = Collections.emptyMap();
        if (verticalOffsets != null) {
            Arrays.fill(verticalOffsets, oldSize, next.length, verticalOffset);
            offsets = previous == null ? new HashMap<>() : new HashMap<>(previous.groundOffsets);
        }
        Float markerOffset = (float) verticalOffset;
        for (int i = oldSize; i < next.length; i++) {
            int offset = i * 4;
            double lat = points[offset], lng = points[offset + 1];
            double radius = points[offset + 2], color = points[offset + 3];
            if (!(lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180
                    && radius > 0 && radius <= Float.MAX_VALUE / 2
                    && color >= 0 && color <= 0xffffffffL && color == (long) color)) {
                throw new IllegalArgumentException("Invalid point at index " + i);
            }
            if (verticalOffsets != null) {
                LatLng position = new LatLng(lat, lng);
                if (verticalOffset > 0) offsets.put(position, markerOffset);
                else offsets.remove(position);
            }
            points[offset] = lng == 180 ? 0 : (lng + 180) / 360;
            points[offset + 1] = worldY(lat);
        }
        groundOffsets = offsets;
        for (int i = 0; i < next.length; i++) insert(root, i, 0, 0, 1, 0);
    }

    private void insert(Node node, int id, double x, double y, double width, int depth) {
        if (node.first < 0) node.first = id;
        node.maxRadius = Math.max(node.maxRadius, points[id * 4 + 2] + offsetFor(id));
        if (node.children == null && (node.size < LEAF_CAPACITY || depth == MAX_DEPTH)) {
            next[id] = node.head;
            node.head = id;
            node.size++;
            return;
        }
        if (node.children == null) {
            node.children = new Node[4];
            // Reinsert in input order to keep each child's representative stable.
            int[] previous = new int[node.size];
            int pos = previous.length;
            for (int p = node.head; p >= 0; p = next[p]) previous[--pos] = p;
            node.head = -1;
            for (int p : previous) insertChild(node, p, x, y, width, depth);
        }
        insertChild(node, id, x, y, width, depth);
    }

    private void insertChild(Node node, int id, double x, double y, double width, int depth) {
        double half = width * 0.5;
        boolean right = points[id * 4] >= x + half;
        boolean bottom = points[id * 4 + 1] >= y + half;
        int quadrant = (bottom ? 2 : 0) + (right ? 1 : 0);
        Node child = node.children[quadrant];
        if (child == null) node.children[quadrant] = child = new Node();
        insert(child, id, right ? x + half : x, bottom ? y + half : y, half, depth + 1);
    }

    interface Sink {
        void dot(float x, float y, float radius, int color);
    }

    static double worldY(double latitude) {
        double sin = Math.sin(Math.toRadians(Math.max(-MERCATOR_LIMIT, Math.min(MERCATOR_LIMIT, latitude))));
        return Math.max(0, Math.min(1, 0.5 - Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI)));
    }

    void draw(NewMassPointProjection frame, Sink sink) {
        if (root.first < 0) return;
        frame.prepare(root.maxRadius);
        // The native map wraps longitude. Select copies visible on either side of the date line.
        for (int copy = frame.firstWorld; copy <= frame.lastWorld; copy++) {
            visit(root, copy, 0, 1, copy, frame, sink);
        }
    }

    private void visit(Node node, double x, double y, double width, int copy,
            NewMassPointProjection frame, Sink sink) {
        int detail = frame.detail(x, y, width, node.maxRadius);
        if (detail == 0) return;
        if (detail == 1 || (node.children == null && node.size > LEAF_CAPACITY)) {
            emit(node.first, copy, frame, sink);
        } else if (node.children == null) {
            for (int p = node.head; p >= 0; p = next[p]) emit(p, copy, frame, sink);
        } else {
            double half = width * 0.5;
            for (int i = 0; i < 4; i++) {
                Node child = node.children[i];
                if (child != null) visit(child, x + (i % 2) * half, y + (i / 2) * half,
                        half, copy, frame, sink);
            }
        }
    }

    private double offsetFor(int id) {
        return verticalOffsets == null ? 0 : verticalOffsets[id];
    }

    private void emit(int id, int copy, NewMassPointProjection frame, Sink sink) {
        int offset = id * 4;
        frame.emit(points[offset] + copy, points[offset + 1], points[offset + 2],
                (int) (long) points[offset + 3], offsetFor(id), sink);
    }
}
