package com.gathin.tvhome;

/**
 * Naki OS: keeps the next tile out of view at the ends of single_row.
 *
 * <p>Each item of the sideways row is a grid column wide, {@code inner / columns} rounded down, so the visible
 * columns end up to {@code columns - 1} px short of the inner edge. The neighbour's card sits {@code margin} (half of
 * cell minus card) into its cell, and when the grid's 10 dp side padding is wider than {@code margin - remainder},
 * 1–2 px of that card showed at the screen edge (7 columns at 1920 px: cell 236, card 192, margin 22, remainder 4,
 * padding 20). The row is clipped {@code margin - remainder} past each inner edge: the neighbour never shows, aligned
 * to either end, while the focused end tile's zoom (a few px past its card, well inside its margin) still has room.
 */
final class RowFit {
    private RowFit() {
    }

    /**
     * The horizontal clip for the row, {left, right} in the grid's own coordinates, or null when the padding already
     * hides the neighbours (no clip needed).
     *
     * @param width    the grid's width, px
     * @param padLeft  its left padding, px
     * @param padRight its right padding, px
     * @param columns  tiles across (the dock size)
     * @param cardW    the tile's card width, px
     */
    static int[] clip(int width, int padLeft, int padRight, int columns, int cardW) {
        if (width <= 0 || columns <= 0) return null;
        int inner = width - padLeft - padRight;
        int cell = inner / columns;
        int remainder = inner - cell * columns;
        int margin = Math.max(0, (cell - cardW) / 2);
        int reach = margin - remainder;
        if (reach >= Math.min(padLeft, padRight)) return null;
        int out = Math.max(0, reach);
        return new int[]{Math.max(0, padLeft - out), Math.min(width, width - padRight + out)};
    }
}
