package net.nestaida.mineriscraft.client.ui.engine;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

/** Two-pass constraint layout with weighted allocation and scroll content measurement. */
public final class UiLayoutEngine {
    public enum Alignment { START, CENTER, END, STRETCH }
    public record Constraints(int maxWidth, int maxHeight) {
        public Constraints {
            if (maxWidth < 0 || maxHeight < 0) throw new IllegalArgumentException("Negative constraints");
        }
    }
    public record MeasuredSize(int width, int height) { }

    private final Map<UiNode, UiRect> bounds = new IdentityHashMap<>();

    public Map<UiNode, UiRect> layout(UiNode root, UiRect viewport) {
        if (root == null || viewport == null) throw new IllegalArgumentException("Root and viewport are required");
        bounds.clear();
        arrange(root, viewport);
        return Collections.unmodifiableMap(new IdentityHashMap<>(bounds));
    }

    public UiRect boundsOf(UiNode node) { return bounds.get(node); }

    public MeasuredSize measure(UiNode node, Constraints constraints) {
        if (!node.visible()) return new MeasuredSize(0, 0);
        int horizontalPadding = node.padding() * 2;
        int verticalPadding = node.padding() * 2;
        int contentWidth = intrinsicTextWidth(node);
        int contentHeight = intrinsicTextHeight(node);

        if (node.kind() == UiNode.Kind.TABS) {
            int headerWidth = node.gap() * Math.max(0, node.children().size() - 1);
            for (UiNode tab : node.children()) headerWidth += intrinsicTextWidth(tab);
            int bodyHeight = 0, bodyWidth = 0;
            if (node.selectedIndex() >= 0 && node.selectedIndex() < node.children().size()) {
                UiNode active = node.children().get(node.selectedIndex());
                for (UiNode child : active.children()) {
                    if (!child.visible()) continue;
                    MeasuredSize childSize = measure(child, new Constraints(constraints.maxWidth(), constraints.maxHeight()));
                    bodyHeight += childSize.height();
                    bodyWidth = Math.max(bodyWidth, childSize.width());
                }
                bodyHeight += active.gap() * Math.max(0, active.children().size() - 1);
            }
            int width = node.widthSizing() == UiNode.Sizing.FIXED ? node.fixedWidth()
                    : node.widthSizing() == UiNode.Sizing.FILL ? constraints.maxWidth()
                    : Math.max(headerWidth, bodyWidth) + horizontalPadding;
            int height = node.heightSizing() == UiNode.Sizing.FIXED ? node.fixedHeight()
                    : node.heightSizing() == UiNode.Sizing.FILL ? constraints.maxHeight() : 24 + bodyHeight + verticalPadding;
            int maxWidth = Math.max(0, Math.min(node.maxWidth(), constraints.maxWidth()));
            int maxHeight = Math.max(0, Math.min(node.maxHeight(), constraints.maxHeight()));
            return new MeasuredSize(clamp(width, Math.min(node.minWidth(), maxWidth), maxWidth),
                    clamp(height, Math.min(node.minHeight(), maxHeight), maxHeight));
        }

        if (!node.children().isEmpty() && node.kind() != UiNode.Kind.SELECT && node.kind() != UiNode.Kind.TAB) {
            boolean row = node.kind() == UiNode.Kind.ROW || node.kind() == UiNode.Kind.TABS;
            int main = 0, cross = 0, visibleCount = 0;
            int childMaxHeight = node.kind() == UiNode.Kind.SCROLL
                    ? Integer.MAX_VALUE : Math.max(0, constraints.maxHeight() - verticalPadding);
            for (UiNode child : node.children()) {
                if (!child.visible()) continue;
                MeasuredSize size = measure(child, new Constraints(
                        Math.max(0, constraints.maxWidth() - horizontalPadding), childMaxHeight));
                main += row ? size.width() : size.height();
                cross = Math.max(cross, row ? size.height() : size.width());
                visibleCount++;
            }
            main += node.gap() * Math.max(0, visibleCount - 1);
            contentWidth = row ? main : cross;
            contentHeight = row ? cross : main;
            if (node.kind() == UiNode.Kind.SCROLL) node.scrollContentHeight(contentHeight);
        }

        int width = switch (node.widthSizing()) {
            case FIXED -> node.fixedWidth();
            case FILL -> constraints.maxWidth();
            case CONTENT -> contentWidth + horizontalPadding;
        };
        int height = switch (node.heightSizing()) {
            case FIXED -> node.fixedHeight();
            case FILL -> constraints.maxHeight();
            case CONTENT -> contentHeight + verticalPadding;
        };
        int maxWidth = Math.max(0, Math.min(node.maxWidth(), constraints.maxWidth()));
        int maxHeight = Math.max(0, Math.min(node.maxHeight(), constraints.maxHeight()));
        int minWidth = Math.min(node.minWidth(), maxWidth);
        int minHeight = Math.min(node.minHeight(), maxHeight);
        width = clamp(width, minWidth, maxWidth);
        height = clamp(height, minHeight, maxHeight);
        return new MeasuredSize(width, height);
    }

    private void arrange(UiNode node, UiRect rect) {
        if (!node.visible()) return;
        bounds.put(node, rect);
        if (node.kind() == UiNode.Kind.SCROLL) measure(node, new Constraints(rect.width(), rect.height()));
        if (node.kind() == UiNode.Kind.SELECT) {
            if (node.dropdownOpen()) {
                int optionY = rect.bottom();
                for (UiNode option : node.children()) {
                    if (!option.visible()) continue;
                    int optionHeight = Math.max(18, measure(option, new Constraints(rect.width(), 24)).height());
                    arrange(option, new UiRect(rect.x(), optionY, rect.width(), optionHeight));
                    optionY += optionHeight;
                }
            }
            return;
        }
        if (node.children().isEmpty() || node.kind() == UiNode.Kind.TAB) return;

        boolean row = node.kind() == UiNode.Kind.ROW || node.kind() == UiNode.Kind.TABS;
        boolean scroll = node.kind() == UiNode.Kind.SCROLL;
        int innerX = rect.x() + node.padding();
        int innerY = rect.y() + node.padding();
        int innerWidth = Math.max(0, rect.width() - node.padding() * 2);
        int innerHeight = Math.max(0, rect.height() - node.padding() * 2);
        int visibleCount = 0;
        for (UiNode child : node.children()) if (child.visible()) visibleCount++;
        int availableMain = (row ? innerWidth : innerHeight)
                - node.gap() * Math.max(0, visibleCount - 1);
        availableMain = Math.max(0, availableMain);

        int fixedTotal = 0;
        float totalWeight = 0;
        int[] preferred = new int[node.children().size()];
        boolean[] fills = new boolean[node.children().size()];
        int[] crossPreferred = new int[node.children().size()];
        for (int i = 0; i < node.children().size(); i++) {
            UiNode child = node.children().get(i);
            if (!child.visible()) continue;
            MeasuredSize measured = measure(child, new Constraints(innerWidth,
                    scroll ? Integer.MAX_VALUE : innerHeight));
            fills[i] = (row ? child.widthSizing() : child.heightSizing()) == UiNode.Sizing.FILL;
            preferred[i] = row ? measured.width() : measured.height();
            crossPreferred[i] = row ? measured.height() : measured.width();
            if (fills[i]) totalWeight += child.weight();
            else fixedTotal += preferred[i];
        }
        int remaining = Math.max(0, availableMain - fixedTotal);
        int cursor = scroll ? -node.scrollOffset() : 0;
        int fillAllocated = 0;
        int fillSeen = 0;
        for (boolean fill : fills) if (fill) fillSeen++;

        for (int i = 0; i < node.children().size(); i++) {
            UiNode child = node.children().get(i);
            if (!child.visible()) continue;
            int mainSize;
            if (fills[i]) {
                fillSeen--;
                mainSize = totalWeight <= 0 ? 0
                        : (fillSeen == 0 ? remaining - fillAllocated
                        : Math.max(0, Math.round(remaining * child.weight() / totalWeight)));
                fillAllocated += mainSize;
            } else mainSize = preferred[i];

            int crossAvailable = row ? innerHeight : innerWidth;
            int crossSize = crossPreferred[i];
            Alignment alignment = child.alignment() != Alignment.START
                    ? child.alignment() : node.alignment();
            if (alignment == Alignment.STRETCH) crossSize = crossAvailable;
            crossSize = Math.min(crossAvailable, Math.max(0, crossSize));
            int crossOffset = switch (alignment) {
                case CENTER -> (crossAvailable - crossSize) / 2;
                case END -> crossAvailable - crossSize;
                default -> 0;
            };
            UiRect childRect = row
                    ? new UiRect(innerX + cursor, innerY + crossOffset, mainSize, crossSize)
                    : new UiRect(innerX + crossOffset, innerY + cursor, crossSize, mainSize);
            arrange(child, childRect);
            cursor += mainSize + node.gap();
        }
        if (node.kind() == UiNode.Kind.TABS && node.selectedIndex() >= 0
                && node.selectedIndex() < node.children().size()) {
            UiNode active = node.children().get(node.selectedIndex());
            int contentY = innerY + 24;
            for (UiNode content : active.children()) {
                if (!content.visible()) continue;
                MeasuredSize size = measure(content, new Constraints(innerWidth, Math.max(0, innerHeight - 24)));
                int h = Math.min(size.height(), Math.max(0, innerY + innerHeight - contentY));
                arrange(content, new UiRect(innerX, contentY, innerWidth, h));
                contentY += h + active.gap();
            }
        }
    }

    private int intrinsicTextWidth(UiNode node) {
        if (node.kind() == UiNode.Kind.SPACER || node.kind() == UiNode.Kind.SEPARATOR) return 0;
        String display = node.kind() == UiNode.Kind.TEXT_FIELD && node.text().isEmpty()
                ? node.placeholder() : node.text();
        int width = 0, lineWidth = 0;
        for (int offset = 0; offset < display.length();) {
            int codePoint = display.codePointAt(offset);
            if (codePoint == '\n') {
                width = Math.max(width, lineWidth);
                lineWidth = 0;
            } else {
                lineWidth += codePoint >= 0x2E80 ? 9 : 6;
            }
            offset += Character.charCount(codePoint);
        }
        width = Math.max(width, lineWidth);
        return width + (node.kind() == UiNode.Kind.BUTTON || node.kind() == UiNode.Kind.CHECKBOX
                || node.kind() == UiNode.Kind.SELECT || node.kind() == UiNode.Kind.TAB
                || node.kind() == UiNode.Kind.LIST_ITEM ? 20 : 0);
    }

    private int intrinsicTextHeight(UiNode node) {
        return switch (node.kind()) {
            case BUTTON, TEXT_FIELD, CHECKBOX, SELECT, TAB, TABS, LIST_ITEM -> node.kind() == UiNode.Kind.TEXT_FIELD && node.multiline()
                    ? Math.max(20, node.lineCount() * 10 + node.padding() * 2) : 20;
            case LABEL -> 10;
            case SEPARATOR -> 1;
            case SPACER -> 0;
            default -> 0;
        };
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }
}
