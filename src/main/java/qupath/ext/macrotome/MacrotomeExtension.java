package qupath.ext.macrotome;

import javafx.scene.control.MenuItem;
import qupath.lib.common.Version;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.extensions.QuPathExtension;

/** Adds Extensions › macrotome › Segment tissue, pen and quality. */
public class MacrotomeExtension implements QuPathExtension {

    private boolean installed;

    @Override
    public void installExtension(QuPathGUI qupath) {
        if (installed)
            return;
        installed = true;
        var item = new MenuItem("Segment tissue, pen and quality…");
        item.setOnAction(e -> MacrotomeDialog.show(qupath));
        qupath.getMenu("Extensions>macrotome", true).getItems().add(item);
    }

    @Override
    public String getName() {
        return "macrotome";
    }

    @Override
    public String getDescription() {
        return "Tissue, pen and quality annotations of whole-slide images with the macrotome SegFormer";
    }

    @Override
    public Version getQuPathVersion() {
        return Version.parse("v0.7.0");
    }
}
