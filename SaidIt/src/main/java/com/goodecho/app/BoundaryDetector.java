package com.goodecho.app;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.function.Consumer;

/** ES01c fixed 60/60 profile, with 45 s and 60 s VAD density windows. */
final class BoundaryDetector {
    static final long RATE = 16000, PAUSE = 60 * RATE, SHORT = 45 * RATE, WAIT = 60 * RATE;
    static final class Edge {
        final long at;
        final boolean speech;

        Edge(long at, boolean speech) { this.at = at; this.speech = speech; }

        long at() { return at; }
        boolean speech() { return speech; }
    }
    static final class Event {
        final String state;
        final long at, available, left, right;

        Event(String state, long at, long available, long left, long right) {
            this.state = state;
            this.at = at;
            this.available = available;
            this.left = left;
            this.right = right;
        }

        String state() { return state; }
        long at() { return at; }
        long available() { return available; }
        long left() { return left; }
        long right() { return right; }
    }
    private static final class Point {
        final long at, integral;
        final boolean speech;

        Point(long at, long integral, boolean speech) {
            this.at = at;
            this.integral = integral;
            this.speech = speech;
        }
    }
    private static final class Candidate {
        long left, right;
        double shortBefore, longBefore, shortAfter;
        boolean announced, measured, enough;
    }

    private final Consumer<Event> listener;
    private final ArrayDeque<Point> history = new ArrayDeque<>();
    private final ArrayDeque<Candidate> pending = new ArrayDeque<>();
    private Candidate gap;
    private long watermark, arrival;
    private boolean speech;

    BoundaryDetector(Consumer<Event> listener) {
        this.listener = listener;
        history.add(new Point(0, 0, false));
    }

    void feed(long watermark, long arrival, Iterable<Edge> edges) {
        if (watermark < this.watermark || watermark > arrival) throw new IllegalStateException("Неверный watermark");
        this.arrival = arrival;
        for (Edge edge : edges) {
            if (edge.at < this.watermark || edge.at > watermark || speech == edge.speech)
                throw new IllegalStateException("Несогласованный край VAD");
            advance(edge.at);
            long count = integral(edge.at);
            speech = edge.speech;
            history.add(new Point(edge.at, count, speech));
            if (history.size() > 4096) throw new IllegalStateException("Превышен лимит истории VAD");
            if (speech) {
                if (gap != null && gap.announced) {
                    gap.right = edge.at;
                    pending.add(gap);
                }
                gap = null;
            } else {
                gap = new Candidate();
                gap.left = edge.at;
                gap.enough = edge.at >= SHORT;
                if (gap.enough) {
                    gap.shortBefore = coverage(edge.at - SHORT, edge.at);
                    gap.longBefore = coverage(Math.max(0, edge.at - WAIT), edge.at);
                }
            }
        }
        advance(watermark);
        this.watermark = watermark;
        while (history.size() > 1) {
            Iterator<Point> it = history.iterator();
            it.next();
            if (it.next().at > watermark - WAIT) break;
            history.removeFirst();
        }
    }

    private void advance(long until) {
        while (true) {
            long next = gap != null && !gap.announced ? gap.left + PAUSE : Long.MAX_VALUE;
            Candidate selected = null;
            for (Candidate c : pending) {
                long time = c.right + (c.measured ? WAIT : SHORT);
                if (time < next) {
                    next = time;
                    selected = c;
                }
            }
            if (next > until) return;
            if (selected == null) {
                gap.announced = true;
                listener.accept(new Event("PROVISIONAL_END", next, arrival, gap.left, -1));
            } else if (!selected.measured) {
                selected.shortAfter = coverage(selected.right, next);
                selected.measured = true;
            } else {
                double a = selected.shortAfter - selected.shortBefore;
                double b = coverage(selected.right, next) - selected.longBefore;
                boolean closed = selected.enough && a * b > 0 && Math.min(Math.abs(a), Math.abs(b)) >= .15;
                listener.accept(new Event(closed ? "CLOSED" : "RESUMED", next, arrival, selected.left, selected.right));
                pending.remove(selected);
            }
        }
    }

    private long integral(long t) {
        for (Iterator<Point> i = history.descendingIterator(); i.hasNext();) {
            Point p = i.next();
            if (p.at <= t) return p.integral + (p.speech ? t - p.at : 0);
        }
        throw new IllegalStateException("Нет истории для времени " + t);
    }

    private double coverage(long lo, long hi) {
        return (double)(integral(hi) - integral(lo)) / (hi - lo);
    }
}
