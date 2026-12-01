package com.liquidj;

import java.nio.file.Files;
import java.nio.file.Path;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.TextField;
import javafx.scene.layout.StackPane;
import javafx.scene.shape.SVGPath;

/** Small vector icons drawn in a 14x14 box. Colours come from the stylesheet. */
final class Icons {

    private static final String TRIANGLE = "M7,1.5 L12.8,12 H1.2 Z M7,5.5 V8.5 M7,10 V10.5";

    private Icons() {
    }

    static Node play() {
        return filled("M3,1.5 L12.5,7 L3,12.5 Z");
    }

    static Node stop() {
        return filled("M2.5,2.5 H11.5 V11.5 H2.5 Z");
    }

    static Node windowMinimize() {
        return stroked("M2.5,7 H11.5");
    }

    static Node windowMaximize() {
        return stroked("M2.5,2.5 H11.5 V11.5 H2.5 Z");
    }

    static Node windowRestore() {
        return stroked("M2.5,4.5 H9.5 V11.5 H2.5 Z M4.5,4.5 V2.5 H11.5 V9.5 H9.5");
    }

    static Node windowClose() {
        return stroked("M3,3 L11,11 M11,3 L3,11");
    }

    static Node console() {
        return stroked("M1.5,2.5 H12.5 V11.5 H1.5 Z M1.5,8 H12.5");
    }

    static Node sidebar() {
        return stroked("M1.5,2.5 H12.5 V11.5 H1.5 Z M5,2.5 V11.5");
    }

    static Node back() {
        return stroked("M8.5,3 L4.5,7 L8.5,11");
    }

    static Node forward() {
        return stroked("M5.5,3 L9.5,7 L5.5,11");
    }

    static Node chevronDown() {
        return stroked("M3.5,5.5 L7,9 L10.5,5.5");
    }

    /** Outline triangle for the Issues navigator tab; warning() is the same shape in the warning colour. */
    static Node issues() {
        return stroked(TRIANGLE);
    }

    /** A branch: three dots joined by two lines, for Source Control. */
    static Node branch() {
        return stroked("M5.5,2.8 A1.5,1.5 0 1,1 2.5,2.8 A1.5,1.5 0 1,1 5.5,2.8 Z"
                + " M5.5,11.2 A1.5,1.5 0 1,1 2.5,11.2 A1.5,1.5 0 1,1 5.5,11.2 Z"
                + " M11.5,4 A1.5,1.5 0 1,1 8.5,4 A1.5,1.5 0 1,1 11.5,4 Z"
                + " M4,4.3 V9.7 M10,5.5 C10,8 4,7.5 4,9.7");
    }

    static Node terminal() {
        return stroked("M2,3.5 L5.5,7 L2,10.5 M7,11 H12");
    }

    static Node rerun() {
        return stroked("M11.5,7 A4.5,4.5 0 1,1 10.2,3.8 M10.5,1.5 V4 H8");
    }

    static Node trash() {
        return stroked("M2.5,3.5 H11.5 M5.5,3.5 V2 H8.5 V3.5 M3.5,3.5 L4.2,12 H9.8 L10.5,3.5");
    }

    /** Three shortening lines, for the filter fields. */
    static Node filter() {
        SVGPath icon = stroked("M2.5,4 H11.5 M4.5,7 H9.5 M6,10 H8");
        icon.getStyleClass().add("icon-filter");
        return icon;
    }

    /** The field with the filter icon inside its left edge; CSS leaves room for it. */
    static StackPane filterBox(TextField field) {
        Node icon = filter();
        icon.setMouseTransparent(true);
        StackPane box = new StackPane(field, icon);
        StackPane.setAlignment(icon, Pos.CENTER_LEFT);
        StackPane.setMargin(icon, new Insets(0, 0, 0, 10));
        return box;
    }

    static Node plus() {
        return stroked("M7,2 V12 M2,7 H12");
    }

    static Node minus() {
        return stroked("M2,7 H12");
    }

    static Node search() {
        return stroked("M6,2 A4,4 0 1,0 6,10 A4,4 0 1,0 6,2 Z M9,9 L12.5,12.5");
    }

    /** Indented code lines, for the Reformat Code toolbar button. */
    static Node formatCode() {
        return stroked("M2,3.5 H12 M4.5,7 H12 M4.5,10.5 H10");
    }

    /** A plus over a minus, for the comparison tab: lines added and removed. */
    static Node compare() {
        return stroked("M7,1.5 V7.5 M4,4.5 H10 M4,11 H10");
    }

    static Node folderOpen() {
        return stroked("M1.5,3 H5.5 L7,4.5 H12.5 V11.5 H1.5 Z");
    }

    static Node success() {
        SVGPath icon = stroked("M2,7.5 L5.5,11 L12,3");
        icon.getStyleClass().add("icon-ok");
        return icon;
    }

    static Node error() {
        SVGPath icon = stroked("M7,1.5 A5.5,5.5 0 1,0 7,12.5 A5.5,5.5 0 1,0 7,1.5 Z M4.8,4.8 L9.2,9.2 M9.2,4.8 L4.8,9.2");
        icon.getStyleClass().add("icon-error");
        return icon;
    }

    static Node warning() {
        SVGPath icon = stroked(TRIANGLE);
        icon.getStyleClass().add("icon-warning");
        return icon;
    }

    static Node folder() {
        SVGPath folder = filled("M1,3 Q1,2 2,2 H5.2 L6.7,3.5 H12 Q13,3.5 13,4.5 V11 Q13,12 12,12 H2 Q1,12 1,11 Z");
        folder.getStyleClass().add("icon-folder");
        return folder;
    }

    /** A steaming coffee cup on a saucer, the usual sign for Java. */
    static Node javaFile() {
        SVGPath cup = stroked("M5.2,1.2 Q4.2,2.4 5.2,3.6 Q6.2,4.8 5.2,5.8 M8.2,1.2 Q7.2,2.4 8.2,3.6 Q9.2,4.8 8.2,5.8"
                + " M2.5,7 H10.5 V9 Q10.5,12 7.5,12 H5.5 Q2.5,12 2.5,9 Z"
                + " M10.5,7.8 Q12.8,7.8 12.8,9.3 Q12.8,10.8 10.2,10.8 M1.5,13.3 H11.5");
        cup.getStyleClass().add("icon-java");
        return box(cup);
    }

    /** Folder, Java cup or plain document, for the tree and the tabs. */
    static Node forFile(Path path) {
        if (Files.isDirectory(path)) {
            return box(folder());
        }
        if (path.getFileName().toString().endsWith(".java")) {
            return javaFile();
        }
        SVGPath document = stroked("M3,1.5 H8.5 L11,4 V12.5 H3 Z M8.5,1.5 V4 H11");
        document.getStyleClass().add("icon-file");
        return box(document);
    }

    /** One 14x14 slot per file icon, so file names line up whatever the shape is. */
    private static StackPane box(Node icon) {
        StackPane slot = new StackPane(icon);
        slot.setMinSize(14, 14);
        slot.setPrefSize(14, 14);
        slot.setMaxSize(14, 14);
        return slot;
    }

    private static SVGPath filled(String content) {
        SVGPath icon = new SVGPath();
        icon.setContent(content);
        icon.getStyleClass().addAll("icon", "icon-filled");
        return icon;
    }

    private static SVGPath stroked(String content) {
        SVGPath icon = new SVGPath();
        icon.setContent(content);
        icon.getStyleClass().addAll("icon", "icon-stroked");
        return icon;
    }
}
