package net.nestaida.mineriscraft.client.ui.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/** Shared visual-line mapping for wrapped text drawing, hit testing and caret navigation. */
public final class UiTextLayout {
    public record Line(int start, int end, boolean hardBreak) { }
    private UiTextLayout() { }

    public static List<Line> wrap(String text, int maxWidth, ToIntFunction<String> width) {
        String value = text == null ? "" : text;
        int limit = Math.max(1, maxWidth);
        ToIntFunction<String> measure = width == null ? String::length : width;
        List<Line> lines = new ArrayList<>();
        int start = 0;
        while (start <= value.length()) {
            int end = start;
            while (end < value.length() && value.charAt(end) != '\n') {
                int next = end + Character.charCount(value.codePointAt(end));
                if (measure.applyAsInt(value.substring(start, next)) > limit && end > start) break;
                end = next;
            }
            boolean hardBreak = end < value.length() && value.charAt(end) == '\n';
            lines.add(new Line(start, end, hardBreak));
            if (hardBreak) {
                start = end + 1;
                if (start == value.length()) { lines.add(new Line(start, start, false)); break; }
            } else if (end >= value.length()) break;
            else start = end;
        }
        if (lines.isEmpty()) lines.add(new Line(0, 0, false));
        return List.copyOf(lines);
    }

    public static int indexAtX(String text, Line line, int pixelX, ToIntFunction<String> width) {
        String segment = text.substring(line.start(), line.end());
        int target = Math.max(0, pixelX), previous = 0, offset = 0;
        while (offset < segment.length()) {
            int next = offset + Character.charCount(segment.codePointAt(offset));
            int left = width.applyAsInt(segment.substring(0, offset));
            int right = width.applyAsInt(segment.substring(0, next));
            if (target < (left + right) / 2) return line.start() + offset;
            previous = next;
            offset = next;
        }
        return line.start() + previous;
    }

    public static int visualLineForIndex(List<Line> lines, int index) {
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            boolean atSoftWrap = index == line.end() && !line.hardBreak()
                    && i + 1 < lines.size() && lines.get(i + 1).start() == index;
            if (index >= line.start() && index <= line.end() && !atSoftWrap) return i;
        }
        return Math.max(0, lines.size() - 1);
    }
}