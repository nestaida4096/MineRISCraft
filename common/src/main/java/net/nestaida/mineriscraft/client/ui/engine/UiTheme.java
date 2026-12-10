package net.nestaida.mineriscraft.client.ui.engine;

/** Immutable palette shared by every component rendered by a screen. */
public record UiTheme(
        int panelBackground,
        int buttonBackground,
        int buttonHover,
        int fieldBackground,
        int text,
        int mutedText,
        int disabledText,
        int accent,
        int separator,
        int fieldBorder) {

    public static final UiTheme DEFAULT = new UiTheme(
            0xE622252B,
            0xFF414852,
            0xFF596474,
            0xFF171A1F,
            0xFFF1F3F5,
            0xFFB8BEC8,
            0xFF777D86,
            0xFF70A7E8,
            0xFF454B55,
            0xFF4B535E
    );
}
