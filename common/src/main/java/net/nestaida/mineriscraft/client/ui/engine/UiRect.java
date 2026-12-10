package net.nestaida.mineriscraft.client.ui.engine;

/** Immutable integer rectangle produced by the layout engine. */
public record UiRect(int x, int y, int width, int height) {
    public int right() { return x + width; }
    public int bottom() { return y + height; }
    public boolean contains(double px, double py) {
        return px >= x && py >= y && px < right() && py < bottom();
    }
}
