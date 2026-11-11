package makamys.neodymium.util;

import net.minecraft.src.Frustrum;
import org.lwjgl.util.vector.Matrix4f;
import org.lwjgl.util.vector.Vector4f;

/**
 * Helper class for frustum culling calculations.
 * Extracts frustum planes from projection and view matrices and tests AABBs against them.
 */
public class FrustumHelper {
    // 6 frustum planes: left, right, bottom, top, near, far
    private final Plane[] planes = new Plane[6];
    
    public FrustumHelper() {
        for (int i = 0; i < 6; i++) {
            planes[i] = new Plane();
        }
    }
    
    /**
     * Extract frustum planes from combined projection * modelView matrix
     */
    public void extractPlanes(Matrix4f mvp) {
        // Left plane
        planes[0].set(
            mvp.m03 + mvp.m00,
            mvp.m13 + mvp.m10,
            mvp.m23 + mvp.m20,
            mvp.m33 + mvp.m30
        );
        
        // Right plane
        planes[1].set(
            mvp.m03 - mvp.m00,
            mvp.m13 - mvp.m10,
            mvp.m23 - mvp.m20,
            mvp.m33 - mvp.m30
        );
        
        // Bottom plane
        planes[2].set(
            mvp.m03 + mvp.m01,
            mvp.m13 + mvp.m11,
            mvp.m23 + mvp.m21,
            mvp.m33 + mvp.m31
        );
        
        // Top plane
        planes[3].set(
            mvp.m03 - mvp.m01,
            mvp.m13 - mvp.m11,
            mvp.m23 - mvp.m21,
            mvp.m33 - mvp.m31
        );
        
        // Near plane
        planes[4].set(
            mvp.m03 + mvp.m02,
            mvp.m13 + mvp.m12,
            mvp.m23 + mvp.m22,
            mvp.m33 + mvp.m32
        );
        
        // Far plane
        planes[5].set(
            mvp.m03 - mvp.m02,
            mvp.m13 - mvp.m12,
            mvp.m23 - mvp.m22,
            mvp.m33 - mvp.m32
        );
        
        // Normalize all planes
        for (Plane plane : planes) {
            plane.normalize();
        }
    }
    
    /**
     * Test if an axis-aligned bounding box intersects or is inside the frustum
     * @param minX minimum X coordinate
     * @param minY minimum Y coordinate
     * @param minZ minimum Z coordinate
     * @param maxX maximum X coordinate
     * @param maxY maximum Y coordinate
     * @param maxZ maximum Z coordinate
     * @return true if the AABB is at least partially visible
     */
    public boolean testAABB(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        for (Plane plane : planes) {
            // Find the p-vertex (most positive vertex along plane normal)
            double pX = plane.a >= 0 ? maxX : minX;
            double pY = plane.b >= 0 ? maxY : minY;
            double pZ = plane.c >= 0 ? maxZ : minZ;
            
            // If p-vertex is outside this plane, the whole box is outside
            if (plane.distance(pX, pY, pZ) < 0) {
                return false;
            }
        }
        return true;
    }
    
    /**
     * Like testAABB for a box of boxes: -1 if it is outside by more than the margin (then so is everything in it),
     * 1 if inside by more than the margin, 0 if its contents need their own test.
     */
    public int classifyAABB(double minX, double minY, double minZ, double maxX, double maxY, double maxZ, float margin) {
        boolean inside = true;
        for (Plane plane : planes) {
            boolean px = plane.a >= 0, py = plane.b >= 0, pz = plane.c >= 0;
            if (plane.distance(px ? maxX : minX, py ? maxY : minY, pz ? maxZ : minZ) < -margin) {
                return -1;
            }
            inside &= plane.distance(px ? minX : maxX, py ? minY : maxY, pz ? minZ : maxZ) > margin;
        }
        return inside ? 1 : 0;
    }

    /**
     * Test if a sphere intersects or is inside the frustum
     * @param centerX sphere center X
     * @param centerY sphere center Y
     * @param centerZ sphere center Z
     * @param radius sphere radius
     * @return true if the sphere is at least partially visible
     */
    public boolean testSphere(double centerX, double centerY, double centerZ, double radius) {
        for (Plane plane : planes) {
            if (plane.distance(centerX, centerY, centerZ) < -radius) {
                return false;
            }
        }
        return true;
    }
    
    /**
     * Represents a plane in 3D space using the equation: ax + by + cz + d = 0
     */
    private static class Plane {
        float a, b, c, d;
        
        void set(float a, float b, float c, float d) {
            this.a = a;
            this.b = b;
            this.c = c;
            this.d = d;
        }
        
        void normalize() {
            float length = (float) Math.sqrt(a * a + b * b + c * c);
            if (length > 0) {
                a /= length;
                b /= length;
                c /= length;
                d /= length;
            }
        }
        
        float distance(double x, double y, double z) {
            return (float) (a * x + b * y + c * z + d);
        }
    }
}
