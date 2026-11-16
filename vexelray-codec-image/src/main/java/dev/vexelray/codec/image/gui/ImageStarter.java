package dev.vexelray.codec.image.gui;

import dev.vexelray.framework.api.Configuration;
import dev.vexelray.framework.api.Default;
import dev.vexelray.framework.api.Provides;
import dev.vexelray.gui.core.Gui;

/**
 * Pictures, as a starter: name it and an application has {@link Textures} for its tree.
 *
 * {@snippet :
 * @VexelApp(name = "pix", title = "Pix", starters = ImageStarter.class)
 * final class PixApp { }
 * }
 *
 * <p>Built with the tree, and nothing else: the textures make each picture on the device the tree is drawn on, which
 * the application installs on the tree when a window first shows it, so nothing binds them to the window and nothing
 * unbinds them at shutdown, and a part that shows pictures is built before the window, as a tree is. A picture asked
 * for before any window has shown the tree is made in the heap, and drawn wherever the tree is.
 *
 * <p><b>A {@code @Default}, because the application may want its own:</b> a {@code @Provides Textures} of the
 * application's (with another budget, say) backs this one off.
 */
@Configuration
public final class ImageStarter {

    /** The pictures, built with the tree. */
    @Default
    @Provides
    public Textures textures(Gui gui) {
        return new Textures(gui);
    }
}
