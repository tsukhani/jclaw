package services.printing;

import java.awt.image.BufferedImage;
import java.io.Closeable;
import java.io.IOException;

/**
 * A document's pages, each rendered when it is asked for. A page is 35 to 139 MB of pixels at 600 DPI, so a caller lets
 * go of one before it asks for the next: a job of 70 pages held at once ran a 2 GB heap out (JF-1795).
 */
public interface PageSource extends Closeable {

    /** How many pages will be printed. */
    int count();

    /** Render the page at {@code index}, counted from 0, into a bitmap of its own. */
    BufferedImage page(int index) throws IOException;
}
