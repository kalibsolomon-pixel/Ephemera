package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import com.ephemera.engine.chunk.PalettedContainerDataCowAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.chunk.Strategy;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Devirtualizes the megamorphic {@code Palette.valueFor} and bimorphic {@code BitStorage.get}
 * interface call sites in {@link PalettedContainer#get(int)}, avoids redundant volatile
 * {@code this.data} re-reads in {@link PalettedContainer#getAndSet(int, Object)}, pools the
 * temporary {@code int[]} scratch buffer inside {@code reencodeContents}, and enables
 * copy-on-write sharing of non-singleton {@link PalettedContainer.Data} snapshots so
 * {@code SectionCopy} and {@code SerializableChunkData} avoid copying {@code SimpleBitStorage}
 * arrays unless a section is subsequently mutated.
 */
@Mixin(PalettedContainer.class)
abstract class PalettedContainerFastMixin<T> {
	@Unique
	private static final ThreadLocal<int[]> EPHEMERA$REENCODE_4096 = new ThreadLocal<>();
	@Unique
	private static final ThreadLocal<int[]> EPHEMERA$REENCODE_64 = new ThreadLocal<>();

	@Shadow private volatile PalettedContainer.Data<T> data;
	@Shadow @Final private Strategy<T> strategy;

	@Shadow public abstract void acquire();
	@Shadow public abstract void release();

	@Shadow
	private PalettedContainer.Data<T> createOrReuseData(PalettedContainer.Data<T> previousData, int bits) {
		throw new AssertionError();
	}

	/**
	 * Serializes {@link PalettedContainer#copy()} against in-flight mutations on this container
	 * so an off-thread copier can never share a {@code Data} instance while a writer is mid-mutation.
	 */
	@WrapMethod(method = "copy")
	private PalettedContainer<T> ephemera$synchronizedCopy(Operation<PalettedContainer<T>> original) {
		synchronized (this) {
			return original.call();
		}
	}

	/**
	 * Shares non-singleton {@link PalettedContainer.Data} on {@link PalettedContainer#copy()} by
	 * setting the monotonic {@code ephemera$shared} flag on {@code srcData}. {@link SingleValuePalette}
	 * and {@link ZeroBitStorage} are excluded because {@code SingleValuePalette.copy()} returns
	 * {@code this} while {@code read()} mutates its value in place.
	 */
	@WrapOperation(
		method = "<init>(Lnet/minecraft/world/level/chunk/PalettedContainer;)V",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;copy()Lnet/minecraft/world/level/chunk/PalettedContainer$Data;"
		)
	)
	private PalettedContainer.Data<T> ephemera$shareDataOnCopy(PalettedContainer.Data<T> srcData,
															   Operation<PalettedContainer.Data<T>> original) {
		if (!EphemeraCommon.config().engineFastPalettedStorage
			|| srcData.palette() instanceof SingleValuePalette<?>
			|| srcData.storage() instanceof ZeroBitStorage
			|| !((Object) srcData instanceof PalettedContainerDataCowAccess cow)) {
			return original.call(srcData);
		}
		cow.ephemera$markShared();
		return srcData;
	}

	@Unique
	private PalettedContainer.Data<T> ephemera$ensureUnshared() {
		PalettedContainer.Data<T> d = this.data;
		if ((Object) d instanceof PalettedContainerDataCowAccess cow && cow.ephemera$isShared()) {
			d = d.copy();
			this.data = d;
		}
		return d;
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates @WrapMethod Operation lambda, int boxing, and varargs allocation on every
	 * single-block write while preserving CoW detach and devirtualizing SimpleBitStorage writes.
	 */
	@Overwrite
	private void set(int index, T value) {
		synchronized (this) {
			@SuppressWarnings("unchecked")
			PalettedContainer<T> self = (PalettedContainer<T>) (Object) this;
			PalettedContainer.Data<T> d = ephemera$ensureUnshared();
			int id = d.palette().idFor(value, self);
			// Re-read once after idFor in case onResize swapped this.data.
			BitStorage stor = this.data.storage();
			if (stor instanceof SimpleBitStorage sbs) {
				sbs.set(index, id);
			} else {
				stor.set(index, id);
			}
		}
	}

	/**
	 * @author Ephemera
	 * @reason Preserves strict {@code ThreadingDetector -> synchronized(this)} lock order across
	 * all mutators while serializing deserialization against concurrent {@link #copy()} snapshots.
	 */
	@Overwrite
	public void read(FriendlyByteBuf buffer) {
		this.acquire();
		try {
			synchronized (this) {
				int bits = buffer.readByte();
				PalettedContainer.Data<T> next = this.createOrReuseData(this.data, bits);
				next.palette().read(buffer, this.strategy.globalMap());
				buffer.readFixedSizeLongArray(next.storage().getRaw());
				this.data = next;
			}
		} finally {
			this.release();
		}
	}

	@WrapMethod(method = "onResize")
	private int ephemera$synchronizedResize(int bits, T value, Operation<Integer> original) {
		synchronized (this) {
			return original.call(bits, value);
		}
	}

	/**
	 * Prevents {@code read(FriendlyByteBuf)} and {@code onResize(int, T)} from reusing a shared
	 * {@link PalettedContainer.Data} in place. Because newly constructed {@code Data} is born
	 * unshared and {@code this.data} is only replaced after deserialization succeeds, mid-packet
	 * failures leave existing snapshots intact.
	 */
	@ModifyVariable(method = "createOrReuseData", at = @At("HEAD"), argsOnly = true, ordinal = 0)
	private PalettedContainer.Data<T> ephemera$neverReuseSharedData(PalettedContainer.Data<T> previousData) {
		if ((Object) previousData instanceof PalettedContainerDataCowAccess cow && cow.ephemera$isShared()) {
			return null;
		}
		return previousData;
	}

	/**
	 * @author Ephemera
	 * @reason Monomorphic type-guarded fast paths avoid megamorphic Palette/BitStorage itable dispatch.
	 */
	@Overwrite
	public T get(int index) {
		PalettedContainer.Data<T> d = this.data;
		Palette<T> pal = d.palette();
		if (pal instanceof SingleValuePalette<T> svp) {
			return svp.valueFor(0);
		}
		BitStorage stor = d.storage();
		int id;
		if (stor instanceof SimpleBitStorage sbs) {
			id = sbs.get(index);
		} else if (stor instanceof ZeroBitStorage) {
			id = 0;
		} else {
			id = stor.get(index);
		}
		if (pal instanceof LinearPalette<T> lp) {
			return lp.valueFor(id);
		}
		return pal.valueFor(id);
	}

	/**
	 * @author Ephemera
	 * @reason Serializes against CoW copy, detaches shared Data before palette/storage mutation,
	 * avoids redundant 3rd volatile data load, and devirtualizes common SimpleBitStorage/LinearPalette writes.
	 */
	@Overwrite
	public T getAndSet(int index, T value) {
		synchronized (this) {
			@SuppressWarnings("unchecked")
			PalettedContainer<T> self = (PalettedContainer<T>) (Object) this;
			PalettedContainer.Data<T> d = ephemera$ensureUnshared();
			int id = d.palette().idFor(value, self);
			// Re-read once after idFor in case onResize swapped this.data.
			d = this.data;
			BitStorage stor = d.storage();
			int prevId = (stor instanceof SimpleBitStorage sbs) ? sbs.getAndSet(index, id) : stor.getAndSet(index, id);
			Palette<T> pal = d.palette();
			if (pal instanceof LinearPalette<T> lp) {
				return lp.valueFor(prevId);
			}
			return pal.valueFor(prevId);
		}
	}

	/**
	 * @author Ephemera
	 * @reason Reuses per-thread scratch int[] for private zero-escape reencodeContents (only read by SimpleBitStorage.<init>).
	 */
	@Overwrite
	private static <T> int[] reencodeContents(BitStorage storage, Palette<T> oldPalette, Palette<T> newPalette) {
		int size = storage.getSize();
		int[] contents;
		if (size == 4096) {
			contents = EPHEMERA$REENCODE_4096.get();
			if (contents == null) {
				contents = new int[4096];
				EPHEMERA$REENCODE_4096.set(contents);
			}
		} else if (size == 64) {
			contents = EPHEMERA$REENCODE_64.get();
			if (contents == null) {
				contents = new int[64];
				EPHEMERA$REENCODE_64.set(contents);
			}
		} else {
			contents = new int[size];
		}
		storage.unpack(contents);
		PaletteResize<T> noResize = PaletteResize.noResizeExpected();
		int prevOld = -1;
		int prevNew = -1;
		for (int i = 0; i < size; i++) {
			int oldId = contents[i];
			if (oldId != prevOld) {
				prevOld = oldId;
				prevNew = newPalette.idFor(oldPalette.valueFor(oldId), noResize);
			}
			contents[i] = prevNew;
		}
		return contents;
	}
}
