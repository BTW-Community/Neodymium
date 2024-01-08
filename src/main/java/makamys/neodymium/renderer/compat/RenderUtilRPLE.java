package makamys.neodymium.renderer.compat;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import makamys.neodymium.config.Config;
import makamys.neodymium.renderer.ChunkMesh;
import makamys.neodymium.renderer.MeshQuad;
import makamys.neodymium.renderer.attribs.AttributeSet;
import makamys.neodymium.util.BufferWriter;

import static makamys.neodymium.renderer.MeshPolygon.DEFAULT_BRIGHTNESS;
import org.lwjgl.opengl.GL11;

import static makamys.neodymium.renderer.MeshQuad.DEFAULT_BRIGHTNESS;
import static makamys.neodymium.renderer.MeshQuad.DEFAULT_COLOR;
import static makamys.neodymium.renderer.MeshPolygon.DEFAULT_COLOR;
import static org.lwjgl.opengl.GL11.GL_FLOAT;
import static org.lwjgl.opengl.GL11.GL_SHORT;
import static org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE;
import static org.lwjgl.opengl.GL11.GL_UNSIGNED_SHORT;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class RenderUtilRPLE implements RenderUtil {
    public static final RenderUtilRPLE INSTANCE = new RenderUtilRPLE();

    public static final int POLYGON_OFFSET_U = 3;

    @Override
    public void readMeshQuad(MeshQuad meshQuad, int[] rawBuffer, int tessellatorVertexSize, int offset, float offsetX, float offsetY, float offsetZ, int drawMode, ChunkMesh.Flags flags) {
        int vertices = drawMode == GL11.GL_TRIANGLES ? 3 : 4;
        for(int vi = 0; vi < vertices; vi++) {
            int i = offset + vi * tessellatorVertexSize;

            meshQuad.xs[vi] = Float.intBitsToFloat(rawBuffer[i]) + offsetX;
            meshQuad.ys[vi] = Float.intBitsToFloat(rawBuffer[i + 1]) + offsetY;
            meshQuad.zs[vi] = Float.intBitsToFloat(rawBuffer[i + 2]) + offsetZ;

            meshQuad.us[vi] = Float.intBitsToFloat(rawBuffer[i + 3]);
            meshQuad.vs[vi] = Float.intBitsToFloat(rawBuffer[i + 4]);

            meshQuad.cs[vi] = flags.hasColor ? rawBuffer[i + 5] : DEFAULT_COLOR;

            // TODO normals?

            if (flags.hasBrightness) {
                meshQuad.bs[vi] = rawBuffer[i + 7];
                meshQuad.bsG[vi] = rawBuffer[i + 8];
                meshQuad.bsB[vi] = rawBuffer[i + 9];
            } else {
                meshQuad.bs[vi] = DEFAULT_BRIGHTNESS;
                meshQuad.bsG[vi] = DEFAULT_BRIGHTNESS;
                meshQuad.bsB[vi] = DEFAULT_BRIGHTNESS;
            }
        }

        if(vertices == 3) {
            // Quadrangulate!
            meshQuad.xs[3] = meshQuad.xs[2];
            meshQuad.ys[3] = meshQuad.ys[2];
            meshQuad.zs[3] = meshQuad.zs[2];

            meshQuad.us[3] = meshQuad.us[2];
            meshQuad.vs[3] = meshQuad.vs[2];

            meshQuad.cs[3] = meshQuad.cs[2];

            meshQuad.bs[3] = meshQuad.bs[2];
            meshQuad.bsG[3] = meshQuad.bsG[2];
            meshQuad.bsB[3] = meshQuad.bsB[2];
        }
    }

    @Override
    public void writeMeshQuadToBuffer(MeshQuad meshQuad, BufferWriter out, int expectedStride) {
        for(int vi = 0; vi < 4; vi++) {
            out.writeFloat(meshQuad.xs[vi]);
            out.writeFloat(meshQuad.ys[vi]);
            out.writeFloat(meshQuad.zs[vi]);

            float u = meshQuad.us[vi];
            float v = meshQuad.vs[vi];

            if(Config.shortUV) {
                out.writeShort((short)(Math.round(u * 32768f)));
                out.writeShort((short)(Math.round(v * 32768f)));
            } else {
                out.writeFloat(u);
                out.writeFloat(v);
            }

            out.writeInt(meshQuad.cs[vi]);

            out.writeInt(meshQuad.bs[vi]);
            out.writeInt(meshQuad.bsG[vi]);
            out.writeInt(meshQuad.bsB[vi]);

            assert out.position() % expectedStride == 0;
        }
    }
    public static final int POLYGON_OFFSET_V = 4;
    public static final int POLYGON_OFFSET_C = 5;
    public static final int POLYGON_OFFSET_BR = 6;
    public static final int POLYGON_OFFSET_BG = 7;
    public static final int POLYGON_OFFSET_BB = 8;

    @Override
    public void polygonize(int[] tessBuffer, int tessOffset, int[] polygonBuffer, int polygonOffset, float offsetX, float offsetY, float offsetZ, ChunkMesh.Flags flags) {
        polygonBuffer[polygonOffset + POLYGON_OFFSET_XPOS] = Float.floatToRawIntBits(Float.intBitsToFloat(tessBuffer[tessOffset]) + offsetX);
        polygonBuffer[polygonOffset + POLYGON_OFFSET_YPOS] = Float.floatToRawIntBits(Float.intBitsToFloat(tessBuffer[tessOffset + 1]) + offsetY);
        polygonBuffer[polygonOffset + POLYGON_OFFSET_ZPOS] = Float.floatToRawIntBits(Float.intBitsToFloat(tessBuffer[tessOffset + 2]) + offsetZ);

        polygonBuffer[polygonOffset + POLYGON_OFFSET_U] = tessBuffer[tessOffset + 3];
        polygonBuffer[polygonOffset + POLYGON_OFFSET_V] = tessBuffer[tessOffset + 4];

        polygonBuffer[polygonOffset + POLYGON_OFFSET_C] = flags.hasColor ? tessBuffer[tessOffset + 5] : DEFAULT_COLOR;

        // TODO normals?

        if (flags.hasBrightness) {
            polygonBuffer[polygonOffset + POLYGON_OFFSET_BR] = tessBuffer[tessOffset + 7];
            polygonBuffer[polygonOffset + POLYGON_OFFSET_BG] = tessBuffer[tessOffset + 8];
            polygonBuffer[polygonOffset + POLYGON_OFFSET_BB] = tessBuffer[tessOffset + 9];
        } else {
            polygonBuffer[polygonOffset + POLYGON_OFFSET_BR] = DEFAULT_BRIGHTNESS;
            polygonBuffer[polygonOffset + POLYGON_OFFSET_BG] = DEFAULT_BRIGHTNESS;
            polygonBuffer[polygonOffset + POLYGON_OFFSET_BB] = DEFAULT_BRIGHTNESS;
        }
    }

    @Override
    public void writeMeshPolygonToBuffer(int[] meshPolygonBuffer, int polygonOffset, BufferWriter out, int expectedStride, int verticesPerPolygon) {
        var vertexSize = vertexSizeInPolygonBuffer();
        for(int vi = 0; vi < verticesPerPolygon; vi++) {
            int offset = polygonOffset + vi * vertexSize;
            out.writeFloat(Float.intBitsToFloat(meshPolygonBuffer[offset + POLYGON_OFFSET_XPOS]));
            out.writeFloat(Float.intBitsToFloat(meshPolygonBuffer[offset + POLYGON_OFFSET_YPOS]));
            out.writeFloat(Float.intBitsToFloat(meshPolygonBuffer[offset + POLYGON_OFFSET_ZPOS]));

            float u = Float.intBitsToFloat(meshPolygonBuffer[offset + POLYGON_OFFSET_U]);
            float v = Float.intBitsToFloat(meshPolygonBuffer[offset + POLYGON_OFFSET_V]);

            if(Config.shortUV) {
                out.writeShort((short)(Math.round(u * 32768f)));
                out.writeShort((short)(Math.round(v * 32768f)));
            } else {
                out.writeFloat(u);
                out.writeFloat(v);
            }

            out.writeInt(meshPolygonBuffer[offset + POLYGON_OFFSET_C]);

            out.writeInt(meshPolygonBuffer[offset + POLYGON_OFFSET_BR]);
            out.writeInt(meshPolygonBuffer[offset + POLYGON_OFFSET_BG]);
            out.writeInt(meshPolygonBuffer[offset + POLYGON_OFFSET_BB]);

            assert out.position() % expectedStride == 0;
        }
    }

    @Override
    public int vertexSizeInTessellator() {
        // pos + uv + color + normal + brightnessRGB + <VertexAPI wasted space>
        return 3 + 2 + 1 + 1 + 3 + 2;
    }

    @Override
    public int vertexSizeInPolygonBuffer() {
        // pos + uv + color + brightnessRGB
        return 3 + 2 + 1 + 3;
    }

    @Override
    public void initVertexAttributes(AttributeSet attributes) {
        attributes.addAttribute("POS", 3, 4, GL_FLOAT);
        if (Config.shortUV) {
            attributes.addAttribute("TEXTURE", 2, 2, GL_UNSIGNED_SHORT);
        } else {
            attributes.addAttribute("TEXTURE", 2, 4, GL_FLOAT);
        }
        attributes.addAttribute("COLOR", 4, 1, GL_UNSIGNED_BYTE);
        attributes.addAttribute("BRIGHTNESS_RED", 2, 2, GL_SHORT);
        attributes.addAttribute("BRIGHTNESS_GREEN", 2, 2, GL_SHORT);
        attributes.addAttribute("BRIGHTNESS_BLUE", 2, 2, GL_SHORT);
    }
}
