package net.nestaida.mineriscraft.client.ui.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Declarative component node. Layout coordinates are deliberately absent:
 * screen authors only describe hierarchy, sizing, state and behavior.
 */
public final class UiNode {
    public enum Kind { ROW, COLUMN, PANEL, LABEL, BUTTON, TEXT_FIELD, SCROLL, LIST, LIST_ITEM, SELECT, TAB, TABS, SPACER, CHECKBOX, SEPARATOR }
    public enum Sizing { CONTENT, FILL, FIXED }

    private final Kind kind;
    private final String id;
    private UiNode parent;
    private String text;
    private String placeholder = "";
    private final List<UiNode> children = new ArrayList<>();
    private Sizing widthSizing = Sizing.CONTENT;
    private Sizing heightSizing = Sizing.CONTENT;
    private int fixedWidth;
    private int fixedHeight;
    private int minWidth;
    private int minHeight;
    private int maxWidth = Integer.MAX_VALUE;
    private int maxHeight = Integer.MAX_VALUE;
    private int maxLength = Integer.MAX_VALUE;
    private float weight = 1.0f;
    private int gap;
    private int padding;
    private int cursor;
    private int selectionAnchor;
    private boolean enabled = true;
    private boolean visible = true;
    private boolean checked;
    private boolean multiline;
    private int scrollOffset;
    private int scrollContentHeight;
    private int horizontalScroll;
    private int selectedIndex = -1;
    private boolean dropdownOpen;
    private int verticalScroll;
    private int preferredVisualColumn = -1;
    private String tooltip = "";
    private Runnable onClick = () -> { };
    private UiLayoutEngine.Alignment alignment = UiLayoutEngine.Alignment.START;

    public UiNode(Kind kind, String id, String text) {
        this.kind = kind;
        this.id = id == null ? "" : id;
        this.text = text == null ? "" : text;
        this.cursor = this.text.length();
        this.selectionAnchor = this.cursor;
    }

    public UiNode onClick(Runnable action) { onClick = action == null ? () -> { } : action; return this; }
    public void click() { if (enabled && visible) onClick.run(); }
    public UiNode setText(String value) {
        text = value == null ? "" : truncate(value, maxLength);
        cursor = clampIndex(cursor);
        selectionAnchor = clampIndex(selectionAnchor);
        horizontalScroll = clampIndex(Math.min(horizontalScroll, text.length()));
        verticalScroll = 0;
        preferredVisualColumn = -1;
        return this;
    }
    public UiNode placeholder(String value) { placeholder = value == null ? "" : value; return this; }
    public UiNode tooltip(String value) { tooltip = value == null ? "" : value; return this; }
    public UiNode horizontalScroll(int value) { horizontalScroll = clampIndex(Math.max(0, Math.min(value, text.length()))); return this; }
    public UiNode selectedIndex(int value) { selectedIndex = Math.max(-1, Math.min(value, children.size() - 1)); return this; }
    public UiNode selectNext() { if (!children.isEmpty()) selectedIndex = (selectedIndex + 1) % children.size(); return this; }
    public UiNode dropdownOpen(boolean value) { dropdownOpen = value; return this; }
    public boolean dropdownOpen() { return dropdownOpen; }
    public UiNode toggleDropdown() { dropdownOpen = !dropdownOpen; return this; }
    public int verticalScroll() { return verticalScroll; }
    public UiNode verticalScroll(int value) { verticalScroll = Math.max(0, value); return this; }
    public int preferredVisualColumn() { return preferredVisualColumn; }
    public UiNode preferredVisualColumn(int value) { preferredVisualColumn = Math.max(-1, value); return this; }
    public UiNode maxLength(int value) { maxLength = Math.max(0, value); setText(text); return this; }
    public UiNode cursor(int value) { cursor = clampIndex(value); selectionAnchor = cursor; preferredVisualColumn = -1; return this; }
    public UiNode selection(int anchor, int caret) {
        selectionAnchor = clampIndex(anchor); cursor = clampIndex(caret); preferredVisualColumn = -1; return this;
    }
    public UiNode enabled(boolean value) { enabled = value; return this; }
    public UiNode visible(boolean value) { visible = value; return this; }
    public UiNode checked(boolean value) { checked = value; return this; }
    public UiNode multiline(boolean value) { multiline = value; return this; }
    public UiNode scrollOffset(int value) { scrollOffset = Math.max(0, Math.min(value, Math.max(0, scrollContentHeight))); return this; }
    public UiNode scrollBy(int amount) { return scrollOffset(scrollOffset + amount); }
    public void scrollContentHeight(int value) { scrollContentHeight = Math.max(0, value); scrollOffset(scrollOffset); }

    private boolean contains(UiNode candidate) {
        if (this == candidate) return true;
        for (UiNode descendant : children) {
            if (descendant.contains(candidate)) return true;
        }
        return false;
    }
    public UiNode add(UiNode child) {
        if (child == null) return this;
        if (child == this || child.parent != null || child.contains(this)) {
            throw new IllegalArgumentException("UI node would create a cycle or already belongs to a tree");
        }
        child.parent = this;
        children.add(child);
        return this;
    }
    public UiNode width(Sizing sizing, int fixed) { widthSizing = sizing; fixedWidth = Math.max(0, fixed); return this; }
    public UiNode height(Sizing sizing, int fixed) { heightSizing = sizing; fixedHeight = Math.max(0, fixed); return this; }
    public UiNode minSize(int width, int height) { minWidth = Math.max(0, width); minHeight = Math.max(0, height); maxWidth = Math.max(maxWidth, minWidth); maxHeight = Math.max(maxHeight, minHeight); return this; }
    public UiNode maxSize(int width, int height) { maxWidth = Math.max(minWidth, width); maxHeight = Math.max(minHeight, height); return this; }
    public UiNode weight(float value) { weight = Float.isFinite(value) ? Math.max(0.0f, value) : 1.0f; return this; }
    public UiNode gap(int value) { gap = Math.max(0, value); return this; }
    public UiNode padding(int value) { padding = Math.max(0, value); return this; }
    public UiNode alignment(UiLayoutEngine.Alignment value) { alignment = value == null ? UiLayoutEngine.Alignment.START : value; return this; }

    public Kind kind() { return kind; }
    public String id() { return id; }
    public UiNode parent() { return parent; }
    public String text() { return text; }
    public String placeholder() { return placeholder; }
    public String tooltip() { return tooltip; }
    public int horizontalScroll() { return horizontalScroll; }
    public int selectedIndex() { return selectedIndex; }
    public int lineCount() { return text.split("\\n", -1).length; }
    public int lineStart(int index) { int i = Math.max(0, Math.min(index, text.length())); while (i > 0 && text.charAt(i - 1) != '\n') i--; return i; }
    public int lineEnd(int index) { int i = Math.max(0, Math.min(index, text.length())); while (i < text.length() && text.charAt(i) != '\n') i++; return i; }
    public int lineAt(int index) { int lines = 0; for (int i = 0; i < Math.min(index, text.length()); i++) if (text.charAt(i) == '\n') lines++; return lines; }
    public int indexAtLineColumn(int line, int column) { int i = 0; while (line > 0 && i < text.length()) if (text.charAt(i++) == '\n') line--; int end = lineEnd(i); return Math.min(end, i + Math.max(0, column)); }
    public List<UiNode> children() { return Collections.unmodifiableList(children); }

    public UiNode findById(String targetId) {
        if (targetId == null) return null;
        if (id.equals(targetId)) return this;
        for (UiNode child : children) {
            UiNode found = child.findById(targetId);
            if (found != null) return found;
        }
        return null;
    }

    public Map<String, UiNode> indexById() {
        Map<String, UiNode> result = new LinkedHashMap<>();
        collectIds(result);
        return Collections.unmodifiableMap(result);
    }

    private void collectIds(Map<String, UiNode> result) {
        if (!id.isEmpty() && result.putIfAbsent(id, this) != null) {
            throw new IllegalStateException("Duplicate UI component id: " + id);
        }
        for (UiNode child : children) child.collectIds(result);
    }
    public Sizing widthSizing() { return widthSizing; }
    public Sizing heightSizing() { return heightSizing; }
    public int fixedWidth() { return fixedWidth; }
    public int fixedHeight() { return fixedHeight; }
    public int minWidth() { return minWidth; }
    public int minHeight() { return minHeight; }
    public int maxWidth() { return maxWidth; }
    public int maxHeight() { return maxHeight; }
    public int maxLength() { return maxLength; }
    public float weight() { return weight; }
    public int gap() { return gap; }
    public int padding() { return padding; }
    public int cursor() { return cursor; }
    public int selectionAnchor() { return selectionAnchor; }
    public int selectionStart() { return Math.min(cursor, selectionAnchor); }
    public int selectionEnd() { return Math.max(cursor, selectionAnchor); }
    public boolean hasSelection() { return cursor != selectionAnchor; }
    public boolean enabled() { return enabled; }
    public boolean visible() { return visible; }
    public boolean checked() { return checked; }
    public boolean multiline() { return multiline; }
    public int scrollOffset() { return scrollOffset; }
    public int scrollContentHeight() { return scrollContentHeight; }
    public UiLayoutEngine.Alignment alignment() { return alignment; }

    public void replaceSelection(String insertion) {
        String value = insertion == null ? "" : insertion;
        int start = selectionStart(), end = selectionEnd();
        int available = Math.max(0, maxLength - (text.length() - (end - start)));
        if (value.length() > available) value = truncate(value, available);
        text = text.substring(0, start) + value + text.substring(end);
        cursor = start + value.length();
        selectionAnchor = cursor;
        horizontalScroll = clampIndex(Math.min(horizontalScroll, text.length()));
        preferredVisualColumn = -1;
    }

    public void moveCursor(int target, boolean extendSelection) {
        cursor = clampIndex(target);
        if (!extendSelection) selectionAnchor = cursor;
        preferredVisualColumn = -1;
    }

    private int clampIndex(int index) {
        int bounded = Math.max(0, Math.min(index, text.length()));
        if (bounded > 0 && bounded < text.length()
                && Character.isLowSurrogate(text.charAt(bounded))) bounded--;
        return bounded;
    }

    private static String truncate(String value, int limit) {
        int end = Math.min(value.length(), limit);
        if (end > 0 && end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))
                && Character.isLowSurrogate(value.charAt(end))) end--;
        return value.substring(0, end);
    }
}
