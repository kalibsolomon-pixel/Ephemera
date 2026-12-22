package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import com.ephemera.engine.chunk.LocalChunkTransferAccess;
import com.ephemera.engine.chunk.PalettedContainerDataCowAccess;
import com.ephemera.engine.chunk.SectionPaletteWriter;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.stream.LongStream;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ThreadingDetector;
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
import org.spongepowered.asm.mixin.injection.Redirect;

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
abstract class PalettedContainerFastMixin<T> implements LocalChunkTransferAccess.Palette {
	@Unique
	private static final ThreadLocal<int[]> EPHEMERA$REENCODE_4096 = new ThreadLocal<>();
	@Unique
	private static final ThreadLocal<int[]> EPHEMERA$REENCODE_64 = new ThreadLocal<>();
	@Unique
	private static final VarHandle EPHEMERA$LOCK_OWNER = ephemera$resolveLockOwnerHandle();
	@Unique
	private static final ThreadingDetector EPHEMERA$UNUSED_DETECTOR = new ThreadingDetector("PalettedContainer");

	@Shadow private volatile PalettedContainer.Data<T> data;
	@Shadow @Final private Strategy<T> strategy;

	@Unique private volatile Thread ephemera$lockOwner;
	@Unique private volatile Thread ephemera$failedThread;

	@Unique
	private static VarHandle ephemera$resolveLockOwnerHandle() {
		try {
			MethodHandles.Lookup lookup = MethodHandles.lookup();
			return lookup.findVarHandle(lookup.lookupClass(), "ephemera$lockOwner", Thread.class);
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	/**
	 * Skips allocating a {@link ThreadingDetector} (and its inner {@code Semaphore},
	 * {@code ReentrantLock}, and both sync nodes — 5 objects / ~200 B per container) in all three
	 * {@link PalettedContainer} constructors; {@link #acquire()} and {@link #release()} below enforce
	 * concurrent-access detection directly via a lock-free {@link VarHandle} CAS.
	 */
	@Redirect(
		method = {
			"<init>(Lnet/minecraft/world/level/chunk/Strategy;Lnet/minecraft/world/level/chunk/Configuration;Lnet/minecraft/util/BitStorage;Lnet/minecraft/world/level/chunk/Palette;)V",
			"<init>(Lnet/minecraft/world/level/chunk/PalettedContainer;)V",
			"<init>(Ljava/lang/Object;Lnet/minecraft/world/level/chunk/Strategy;)V"
		},
		at = @At(
			value = "NEW",
			target = "(Ljava/lang/String;)Lnet/minecraft/util/ThreadingDetector;"
		)
	)
	private static ThreadingDetector ephemera$skipThreadingDetector(String name) {
		return EPHEMERA$UNUSED_DETECTOR;
	}

	/**
	 * @author Ephemera
	 * @reason Lock-free VarHandle owner CAS eliminates ThreadingDetector's 5 heap objects per
	 *         container and reduces uncontended acquire/release to a single atomic CAS while still
	 *         throwing vanilla's {@code ThreadingDetector.makeThreadingException} on concurrent
	 *         or reentrant access.
	 */
	@Overwrite
	public void acquire() {
		Thread current = Thread.currentThread();
		if (!EPHEMERA$LOCK_OWNER.compareAndSet(this, (Thread) null, current)) {
			Thread holder = this.ephemera$lockOwner;
			if (holder != null && holder != current) {
				this.ephemera$failedThread = current;
			}
			throw ThreadingDetector.makeThreadingException("PalettedContainer", holder);
		}
	}

	/**
	 * @author Ephemera
	 * @reason Pairs with the VarHandle {@link #acquire()} fast path and reports any contending
	 *         thread that attempted to acquire while this container was locked.
	 */
	@Overwrite
	public void release() {
		Thread failed = this.ephemera$failedThread;
		this.ephemera$lockOwner = null;
		if (failed != null) {
			this.ephemera$failedThread = null;
			throw ThreadingDetector.makeThreadingException("PalettedContainer", failed);
		}
	}

	@Shadow
	private PalettedContainer.Data<T> createOrReuseData(PalettedContainer.Data<T> previousData, int bits) {
		throw new AssertionError();
	}

	/**
	 * @author Ephemera
	 * @reason Serializes {@link PalettedContainer#copy()} against in-flight mutations on this
	 *         container without MixinExtras {@code @WrapMethod} {@code Operation} closure or
	 *         varargs allocations (~1.6 MB/6 s saved in terrain vista).
	 */
	@Overwrite
	public PalettedContainer<T> copy() {
		synchronized (this) {
			@SuppressWarnings("unchecked")
			PalettedContainer<T> self = (PalettedContainer<T>) (Object) this;
			// SingleValuePalette.copy() returns itself. A later same-width read mutates the value.
			if (data.palette() instanceof SingleValuePalette<?>) return self.recreate();
			return PalettedContainerCopyInvoker.ephemera$newCopy(self);
		}
	}

	@Override
	@SuppressWarnings("unchecked")
	public void ephemera$importStates(PalettedContainer<?> source) {
		PalettedContainerFastMixin<T> snapshot = (PalettedContainerFastMixin<T>) (Object) source;
		PalettedContainer.Data<T> incoming;
		synchronized (snapshot) {
			// The packet copy already marked non-singleton data shared. Avoid creating a
			// second throwaway container just to unwrap that same immutable data.
			PalettedContainer.Data<T> current = snapshot.data;
			incoming = (Object) current instanceof PalettedContainerDataCowAccess cow && cow.ephemera$isShared()
				? current : ((PalettedContainerFastMixin<T>) (Object) source.copy()).data;
		}
		acquire();
		try {
			synchronized (this) {
				data = incoming;
			}
		} finally {
			release();
		}
	}

	@Override
	public Object ephemera$singleValue() {
		PalettedContainer.Data<T> d = this.data;
		if (d.palette() instanceof SingleValuePalette<T> svp) {
			return svp.valueFor(0);
		}
		if (d.storage() instanceof ZeroBitStorage) {
			return d.palette().valueFor(0);
		}
		return null;
	}

	@Override
	@SuppressWarnings("unchecked")
	public PalettedContainer<?> ephemera$createSingle(Object value) {
		return new PalettedContainer<>((T) value, this.strategy);
	}

	/**
	 * Shares non-singleton {@link PalettedContainer.Data} on {@link PalettedContainer#copy()} by
	 * setting the monotonic {@code ephemera$shared} flag on {@code srcData}. {@link SingleValuePalette}
	 * and {@link ZeroBitStorage} are excluded because {@code SingleValuePalette.copy()} returns
	 * {@code this} while {@code read()} mutates its value in place.
	 */
	@Redirect(
		method = "<init>(Lnet/minecraft/world/level/chunk/PalettedContainer;)V",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;copy()Lnet/minecraft/world/level/chunk/PalettedContainer$Data;"
		)
	)
	private PalettedContainer.Data<T> ephemera$shareDataOnCopy(PalettedContainer.Data<T> srcData) {
		if (!EphemeraCommon.config().engineFastPalettedStorage
			|| srcData.palette() instanceof SingleValuePalette<?>
			|| srcData.storage() instanceof ZeroBitStorage
			|| !((Object) srcData instanceof PalettedContainerDataCowAccess cow)) {
			return srcData.copy();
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
			int prevId = ephemera$replaceId(stor, index, id);
			Palette<T> pal = d.palette();
			if (pal instanceof LinearPalette<T> lp) {
				return lp.valueFor(prevId);
			}
			return pal.valueFor(prevId);
		}
	}

	@Unique
	private static int ephemera$replaceId(BitStorage stor, int index, int id) {
		if (stor.getClass() == ZeroBitStorage.class && id == 0 && index >= 0 && index < stor.getSize()) {
			return 0;
		}
		return stor instanceof SimpleBitStorage sbs ? sbs.getAndSet(index, id) : stor.getAndSet(index, id);
	}

	// pack() builds a fresh SimpleBitStorage after palette remapping. Never lend data.storage().
	@Redirect(method = "pack", at = @At(value = "INVOKE", target = "Ljava/util/Arrays;stream([J)Ljava/util/stream/LongStream;"))
	private LongStream ephemera$ownedPacking(long[] packed) {
		return SectionPaletteWriter.packed(this, packed);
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
