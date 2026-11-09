package makamys.neodymium.gui;

import java.util.List;
import java.util.TreeSet;

import makamys.neodymium.mixin.GuiButtonAccessor;
import net.minecraft.src.GuiButton;

/**
 * Places the "Neodymium..." button in Video Settings where it doesn't collide with the buttons that are there
 * (vanilla's, BTW's or other mods'): a free cell of the two-column options grid, else beside "Done", else the
 * top right corner.
 */
public final class SettingsButton {
    /** Unlikely to be used by anyone else ("ND"). */
    public static final int ID = 0x4E44;
    private static final String LABEL = "Neodymium...";
    private static final int DONE = 200, ROW = 24;

    private SettingsButton() {}

    @SuppressWarnings("unchecked")
    public static void add(List<?> buttonList, int width, int height) {
        List<GuiButton> buttons = (List<GuiButton>) buttonList;
        buttons.add(place(buttons, width, height));
    }

    private static GuiButton place(List<GuiButton> buttons, int width, int height) {
        int left = width / 2 - 155, right = width / 2 + 5;
        GuiButton done = null;
        TreeSet<Integer> rows = new TreeSet<>();
        for (GuiButton b : buttons) {
            if (b.id == DONE)
                done = b;
            else if (b.drawButton && (b.xPosition == left || b.xPosition == right))
                rows.add(b.yPosition);
        }
        int limit = done != null ? done.yPosition - 2 : height - 4;
        // The rows of the options grid, and the row after them (vanilla's grid if there are no options)
        if (rows.isEmpty())
            rows.add(height / 7);
        rows.add(rows.last() + ROW);
        for (int y : rows) {
            if (y + 20 > limit)
                break;
            for (int x : new int[]{left, right})
                if (isFree(buttons, null, x, y, 150, 20))
                    return new GuiButton(ID, x, y, 150, 20, LABEL);
        }
        // Share the row of "Done": it moves to the right half
        if (done != null && isFree(buttons, done, left, done.yPosition, 310, 20)) {
            buttons.set(buttons.indexOf(done), new GuiButton(DONE, right, done.yPosition, 150, 20, done.displayString));
            return new GuiButton(ID, left, done.yPosition, 150, 20, LABEL);
        }
        return new GuiButton(ID, width - 104, 4, 100, 20, LABEL);
    }

    private static boolean isFree(List<GuiButton> buttons, GuiButton ignore, int x, int y, int w, int h) {
        for (GuiButton b : buttons) {
            if (b == ignore || !b.drawButton)
                continue;
            GuiButtonAccessor a = (GuiButtonAccessor) b;
            if (x < b.xPosition + a.nd$getWidth() && b.xPosition < x + w && y < b.yPosition + a.nd$getHeight() && b.yPosition < y + h)
                return false;
        }
        return true;
    }
}
