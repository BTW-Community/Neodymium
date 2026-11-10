package makamys.neodymium.lod;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static makamys.neodymium.lod.LodMath.*;

public final class LodRegionIO {
    private static final int MAGIC = 0x4E444C44; // "NDLD"
    private static final int VERSION = 15; // bump when sampling/colors change, so old caches are rebuilt

    public static final class TileData {
        public final int level, tx, tz;
        public final short[] height;
        public final int[] color, aux;
        public final short[] topState, sideState, ground;
        public final int[] groundColor;
        public final short[] groundState, groundSideState;
        public final byte[] slab;
        public final byte[] flags;

        public TileData(int level, int tx, int tz, short[] height, int[] color, int[] aux, short[] topState, short[] sideState,
                        short[] ground, int[] groundColor, short[] groundState, short[] groundSideState, byte[] slab, byte[] flags) {
            this.ground = ground;
            this.groundColor = groundColor;
            this.groundState = groundState;
            this.groundSideState = groundSideState;
            this.slab = slab;
            this.level = level;
            this.tx = tx;
            this.tz = tz;
            this.height = height;
            this.color = color;
            this.aux = aux;
            this.topState = topState;
            this.sideState = sideState;
            this.flags = flags;
        }

        public static TileData copyOf(LodTile t) {
            return new TileData(t.level, t.tx, t.tz, t.height.clone(), t.color.clone(), t.aux.clone(),
                    t.topState.clone(), t.sideState.clone(), t.ground.clone(), t.groundColor.clone(),
                    t.groundState.clone(), t.groundSideState.clone(), t.slab.clone(), t.flags.clone());
        }
    }

    private LodRegionIO() {}

    public static File fileFor(File dir, int level, int rx, int rz) {
        return new File(dir, "L" + level + File.separator + rx + "." + rz + ".lod");
    }

    public static List<TileData> read(File dir, int level, int rx, int rz, int colorSignature) throws IOException {
        File f = fileFor(dir, level, rx, rz);
        List<TileData> out = new ArrayList<>();
        if (!f.isFile())
            return out;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(new FileInputStream(f))))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION || in.readInt() != colorSignature)
                return out;
            if (in.readInt() != level || in.readInt() != rx || in.readInt() != rz)
                return out;
            int count = in.readInt();
            for (int n = 0; n < count; n++) {
                int lx = in.readUnsignedByte(), lz = in.readUnsignedByte();
                short[] h = new short[CELL_COUNT], ts = new short[CELL_COUNT], ss = new short[CELL_COUNT];
                int[] c = new int[CELL_COUNT], a = new int[CELL_COUNT];
                byte[] fl = new byte[CELL_COUNT];
                in.readFully(fl);
                for (int i = 0; i < CELL_COUNT; i++)
                    h[i] = in.readShort();
                for (int i = 0; i < CELL_COUNT; i++)
                    c[i] = in.readInt();
                for (int i = 0; i < CELL_COUNT; i++)
                    a[i] = in.readInt();
                for (int i = 0; i < CELL_COUNT; i++)
                    ts[i] = in.readShort();
                for (int i = 0; i < CELL_COUNT; i++)
                    ss[i] = in.readShort();
                short[] gr = new short[CELL_COUNT];
                int[] gc = new int[CELL_COUNT];
                for (int i = 0; i < CELL_COUNT; i++)
                    gr[i] = in.readShort();
                for (int i = 0; i < CELL_COUNT; i++)
                    gc[i] = in.readInt();
                short[] gs = new short[CELL_COUNT], gss = new short[CELL_COUNT];
                byte[] sl = new byte[CELL_COUNT];
                for (int i = 0; i < CELL_COUNT; i++)
                    gs[i] = in.readShort();
                for (int i = 0; i < CELL_COUNT; i++)
                    gss[i] = in.readShort();
                in.readFully(sl);
                out.add(new TileData(level, (rx << REGION_SHIFT) + lx, (rz << REGION_SHIFT) + lz, h, c, a, ts, ss, gr, gc, gs, gss, sl, fl));
            }
        }
        return out;
    }

    public static void write(File dir, int level, int rx, int rz, List<TileData> tiles, int colorSignature) throws IOException {
        File f = fileFor(dir, level, rx, rz);
        f.getParentFile().mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        int count = 0;
        for (TileData t : tiles)
            if (hasData(t))
                count++;
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(new FileOutputStream(tmp))))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeInt(colorSignature);
            out.writeInt(level);
            out.writeInt(rx);
            out.writeInt(rz);
            out.writeInt(count);
            for (TileData t : tiles) {
                if (!hasData(t))
                    continue;
                out.writeByte(t.tx - (rx << REGION_SHIFT));
                out.writeByte(t.tz - (rz << REGION_SHIFT));
                out.write(t.flags);
                for (int i = 0; i < CELL_COUNT; i++)
                    out.writeShort(t.height[i]);
                for (int i = 0; i < CELL_COUNT; i++)
                    out.writeInt(t.color[i]);
                for (int i = 0; i < CELL_COUNT; i++)
                    out.writeInt(t.aux[i]);
                for (int i = 0; i < CELL_COUNT; i++)
                    out.writeShort(t.topState[i]);
                for (int i = 0; i < CELL_COUNT; i++)
                    out.writeShort(t.sideState[i]);
                for (int i = 0; i < CELL_COUNT; i++)
                    out.writeShort(t.ground[i]);
                for (int i = 0; i < CELL_COUNT; i++)
                    out.writeInt(t.groundColor[i]);
                for (int i = 0; i < CELL_COUNT; i++)
                    out.writeShort(t.groundState[i]);
                for (int i = 0; i < CELL_COUNT; i++)
                    out.writeShort(t.groundSideState[i]);
                out.write(t.slab);
            }
        }
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static boolean hasData(TileData t) {
        for (byte b : t.flags)
            if ((b & LodTile.KNOWN) != 0)
                return true;
        return false;
    }
}
