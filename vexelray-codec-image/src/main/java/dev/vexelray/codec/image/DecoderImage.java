package dev.vexelray.codec.image;

import dev.vexelray.os.Handles;
import dev.vexelray.vulkan.present.ImageImport;
import dev.vexelray.vulkan.present.PlaneLayout;

/**
 * An image a video's decoder decoded into on the GPU, as the decoding process describes it to whoever shows its frames
 * (vexelray-gui's docs/plans/device-feed.md, open question 5): how to make an image of the same parameters on the same
 * GPU, its memory and timeline semaphore as handles of process {@code pid}, and how its planes convert. What a
 * {@link Playable.Lender} is given to import once ({@link Playable.Lender#importImage}), before frames are handed over in
 * the image by reference.
 *
 * <p>Nothing in it is trusted: the handles are taken out of {@code pid} ({@link #take}), so one that is not that
 * process's fails there, and every number is checked against the importing device before anything is made
 * ({@code FeedSlots.importImage}).
 *
 * @param pid             the process the handles are of: the decoder's
 * @param format          the image's {@code VkFormat}: NV12 or P010, multi-planar
 * @param width           its extent: the coded size, at least the frame's
 * @param height          its extent
 * @param flags           its {@code VkImageCreateFlags}
 * @param usage           its {@code VkImageUsageFlags}
 * @param tiling          its {@code VkImageTiling}
 * @param families        the queue families it is shared among
 * @param memoryBytes     its memory's size
 * @param memoryType      its memory's type index
 * @param dedicated       whether its memory is its alone
 * @param memoryHandle    process {@code pid}'s handle to the memory
 * @param semaphoreHandle process {@code pid}'s handle to the timeline semaphore its decodes signal
 * @param codecOperation  its video profile's codec operation
 * @param chroma          the profile's chroma subsampling
 * @param lumaDepth       the profile's luma bit depth
 * @param chromaDepth     the profile's chroma bit depth
 * @param usageHints      the profile's decode usage hints, or -1 for none
 * @param codecProfile    the codec's own profile number
 * @param codecDetail     the codec's other profile field, or 0
 * @param planes          how its planes convert to RGB: the stream's matrix and range
 */
public record DecoderImage(long pid, int format, int width, int height, int flags, int usage, int tiling,
                           int[] families, long memoryBytes, int memoryType, boolean dedicated, long memoryHandle,
                           long semaphoreHandle, int codecOperation, int chroma, int lumaDepth, int chromaDepth,
                           int usageHints, int codecProfile, int codecDetail, PlaneLayout planes) {

    public DecoderImage {
        families = families.clone();
    }

    @Override
    public int[] families() {
        return families.clone();
    }

    /** The same image, its handles said to be process {@code pid}'s: what its importer knows the decoder's process by. */
    public DecoderImage inProcess(long pid) {
        return new DecoderImage(pid, format, width, height, flags, usage, tiling, families, memoryBytes, memoryType,
                dedicated, memoryHandle, semaphoreHandle, codecOperation, chroma, lumaDepth, chromaDepth, usageHints,
                codecProfile, codecDetail, planes);
    }

    /**
     * The handles taken out of the decoder's process into this one ({@link Handles#take}), and the image described as
     * this process imports it. Throws, with whatever was taken closed again, when either will not be taken.
     */
    public ImageImport take() {
        long memory = Handles.take(pid, memoryHandle);
        long semaphore;
        try {
            semaphore = Handles.take(pid, semaphoreHandle);
        } catch (RuntimeException e) {
            Handles.close(memory);
            throw e;
        }
        return new ImageImport(format, width, height, flags, usage, tiling, families, memoryBytes, memoryType, dedicated,
                memory, semaphore, codecOperation, chroma, lumaDepth, chromaDepth, usageHints, codecProfile,
                codecDetail, planes);
    }
}
