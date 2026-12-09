package com.prismpod.filament;

/** Fixed-step position constraints for a skinned, pinned bone segment. */
final class ClothDynamics {
    static final float STEP = 1f / 60f;
    private static final float EPSILON = 1e-7f;

    record Surface(float minX, float maxX, float minZ, float maxZ, float top) {}

    static final class Capsule {
        private float x, y, z, dx, dy, dz, axisX, axisY, axisZ, inverseLengthSquared, radius;
        private float minX, maxX, minY, maxY, minZ, maxZ;
        private Capsule[] intermediate;
        private int intermediateCount;

        void move(float x, float y, float z, float endX, float endY, float endZ, float radius, int steps) {
            if (this.x == x && this.y == y && this.z == z && this.radius == radius
                    && dx == endX - x && dy == endY - y && dz == endZ - z) {
                intermediateCount = 0;
                return;
            }
            // The body moves with the avatar between rendered frames. Each cloth substep
            // uses the matching capsule pose, including the final pose on the last substep.
            intermediateCount = this.radius > 0f ? Math.max(0, steps - 1) : 0;
            if (intermediateCount > 0) {
                if (intermediate == null || intermediate.length < intermediateCount) {
                    intermediate = new Capsule[intermediateCount];
                }
                for (int i = 0; i < intermediateCount; i++) {
                    if (intermediate[i] == null) intermediate[i] = new Capsule();
                    float fraction = (i + 1f) / steps;
                    intermediate[i].set(lerp(this.x, x, fraction), lerp(this.y, y, fraction),
                            lerp(this.z, z, fraction), lerp(this.x + dx, endX, fraction),
                            lerp(this.y + dy, endY, fraction), lerp(this.z + dz, endZ, fraction),
                            lerp(this.radius, radius, fraction));
                }
            }
            setPose(x, y, z, endX, endY, endZ, radius);
        }

        private Capsule atSubstep(int substep) {
            return substep >= 0 && substep < intermediateCount ? intermediate[substep] : this;
        }

        private boolean nearDuringSteps(float x, float y, float z, float extent) {
            if (near(x, y, z, extent)) return true;
            for (int i = 0; i < intermediateCount; i++) {
                if (intermediate[i].near(x, y, z, extent)) return true;
            }
            return false;
        }

        void set(float x, float y, float z, float endX, float endY, float endZ, float radius) {
            intermediateCount = 0;
            setPose(x, y, z, endX, endY, endZ, radius);
        }

        private void setPose(float x, float y, float z, float endX, float endY, float endZ, float radius) {
            this.x = x;
            this.y = y;
            this.z = z;
            dx = endX - x;
            dy = endY - y;
            dz = endZ - z;
            float squared = dot(dx, dy, dz, dx, dy, dz);
            inverseLengthSquared = squared > EPSILON ? 1f / squared : 0f;
            float inverseLength = (float) Math.sqrt(inverseLengthSquared);
            axisX = dx * inverseLength;
            axisY = dy * inverseLength;
            axisZ = dz * inverseLength;
            this.radius = radius;
            minX = Math.min(x, endX) - radius;
            maxX = Math.max(x, endX) + radius;
            minY = Math.min(y, endY) - radius;
            maxY = Math.max(y, endY) + radius;
            minZ = Math.min(z, endZ) - radius;
            maxZ = Math.max(z, endZ) + radius;
        }

        private boolean near(float x, float y, float z, float extent) {
            return radius > 0f && x >= minX - extent && x <= maxX + extent
                    && y >= minY - extent && y <= maxY + extent
                    && z >= minZ - extent && z <= maxZ + extent;
        }

        private boolean overlapsLink(float ax, float ay, float az, float bx, float by, float bz, float padding) {
            return radius > 0f && Math.max(ax, bx) >= minX - padding && Math.min(ax, bx) <= maxX + padding
                    && Math.max(ay, by) >= minY - padding && Math.min(ay, by) <= maxY + padding
                    && Math.max(az, bz) >= minZ - padding && Math.min(az, bz) <= maxZ + padding;
        }
    }

    static final class Link {
        private final float attraction;
        private final float retention;
        private final float gravityX, gravityY, gravityZ;
        private final float swingCosine;
        private final Capsule[] colliders, candidates;
        private final boolean segmentContacts;
        private float anchorX, anchorY, anchorZ;
        private float tipX, tipY, tipZ;
        private float previousX, previousY, previousZ;
        private float targetX, targetY, targetZ, length, radius, surfaceRadius, guideWeight;
        private boolean initialized;

        Link(float stiffness, float retention, float gravityX, float gravityY, float gravityZ, float swingCosine,
             Capsule[] colliders, boolean segmentContacts) {
            attraction = stiffness * STEP * STEP;
            this.retention = retention;
            this.gravityX = gravityX * STEP * STEP;
            this.gravityY = gravityY * STEP * STEP;
            this.gravityZ = gravityZ * STEP * STEP;
            this.swingCosine = swingCosine;
            this.colliders = colliders;
            candidates = new Capsule[colliders.length];
            this.segmentContacts = segmentContacts;
        }

        void reset() {
            initialized = false;
        }

        boolean pose(float rootX, float rootY, float rootZ, float dx, float dy, float dz,
                     float radius, float surfaceRadius) {
            float length = magnitude(dx, dy, dz);
            if (!(length > .0001f) || !Float.isFinite(length)
                    || !Float.isFinite(rootX) || !Float.isFinite(rootY) || !Float.isFinite(rootZ)) {
                reset();
                return false;
            }
            float mx = rootX - anchorX, my = rootY - anchorY, mz = rootZ - anchorZ;
            float resetDistance = Math.max(.55f, length * 5f);
            anchorX = rootX;
            anchorY = rootY;
            anchorZ = rootZ;
            targetX = dx / length;
            targetY = dy / length;
            targetZ = dz / length;
            guideWeight = 0f;
            this.length = length;
            this.radius = radius;
            this.surfaceRadius = surfaceRadius;
            if (!initialized || dot(mx, my, mz, mx, my, mz) > resetDistance * resetDistance) {
                tipX = previousX = anchorX + dx;
                tipY = previousY = anchorY + dy;
                tipZ = previousZ = anchorZ + dz;
                initialized = true;
            }
            return true;
        }

        void guideAlongFloor(float x, float z, float weight) {
            float horizontal = magnitude(x, 0, z);
            if (weight <= 0f || horizontal < .0001f) return;
            float y = clamp((surfaceRadius - anchorY) / length, -.68f, .22f);
            float scale = (float) Math.sqrt(1f - y * y) / horizontal;
            x = targetX + (x * scale - targetX) * weight;
            y = targetY + (y - targetY) * weight;
            z = targetZ + (z * scale - targetZ) * weight;
            float size = magnitude(x, y, z);
            if (size < .0001f) return;
            targetX = x / size;
            targetY = y / size;
            targetZ = z / size;
            guideWeight = weight;
        }

        int step(int steps, Surface ledge) {
            // This link's tip stays inside its reach for every contact pass in this pose.
            int nearby = 0;
            if (steps > 0 || segmentContacts) {
                float reach = length + radius + .00002f;
                for (Capsule collider : colliders) {
                    boolean inReach = segmentContacts
                            ? collider.nearDuringSteps(anchorX, anchorY, anchorZ, reach)
                            : collider.near(anchorX, anchorY, anchorZ, reach);
                    if (inReach) candidates[nearby++] = collider;
                }
            }
            if (steps == 0) {
                projectLength();
                if (!segmentContacts) {
                    if (ledge != null) projectLedge(ledge);
                    clipPlane(0, -1, 0, anchorY - surfaceRadius);
                    return 0;
                }
                return solveContacts(nearby, ledge, -1) ? 1 : 0;
            }
            int contactFrames = 0;
            float pull = attraction + guideWeight * .18f;
            float damping = retention * (1f - guideWeight * .46f);
            for (int tick = 0; tick < steps; tick++) {
                float startX = tipX;
                float startY = tipY;
                float startZ = tipZ;
                float vx = tipX - previousX;
                float vy = tipY - previousY;
                float vz = tipZ - previousZ;
                float speedSquared = dot(vx, vy, vz, vx, vy, vz);
                float speedLimit = length * .38f;
                float inertia = speedSquared > speedLimit * speedLimit
                        ? damping * speedLimit / (float) Math.sqrt(speedSquared) : damping;
                tipX += vx * inertia + (anchorX + targetX * length - tipX) * pull + gravityX;
                tipY += vy * inertia + (anchorY + targetY * length - tipY) * pull + gravityY;
                tipZ += vz * inertia + (anchorZ + targetZ * length - tipZ) * pull + gravityZ;
                projectLength();
                clipPlane(-targetX, -targetY, -targetZ, -length * swingCosine);
                boolean contact = solveContacts(nearby, ledge, tick);
                if (contact && segmentContacts) {
                    // Keep part of the incoming velocity and discard the positional correction.
                    float contactInertia = inertia * .35f;
                    previousX = tipX - vx * contactInertia;
                    previousY = tipY - vy * contactInertia;
                    previousZ = tipZ - vz * contactInertia;
                } else {
                    float friction = contact ? .37f : 0f;
                    previousX = startX + (tipX - startX) * friction;
                    previousY = startY + (tipY - startY) * friction;
                    previousZ = startZ + (tipZ - startZ) * friction;
                }
                if (contact) contactFrames++;
            }
            return contactFrames;
        }

        void direction(float[] result) {
            result[0] = tipX - anchorX;
            result[1] = tipY - anchorY;
            result[2] = tipZ - anchorZ;
        }

        private boolean solveContacts(int nearby, Surface ledge, int substep) {
            boolean contact = false;
            int passes = segmentContacts ? 4 : 3;
            for (int pass = 0; pass < passes; pass++) {
                boolean hit = false;
                for (int candidate = 0; candidate < nearby; candidate++) {
                    Capsule capsule = candidates[candidate];
                    hit |= segmentContacts ? projectSegment(capsule.atSubstep(substep)) : projectCapsule(capsule);
                }
                if (ledge != null) hit |= projectLedge(ledge);
                hit |= clipPlane(0, -1, 0, anchorY - surfaceRadius);
                if (!hit) break;
                contact = true;
            }
            return contact;
        }

        private void projectLength() {
            float x = tipX - anchorX, y = tipY - anchorY, z = tipZ - anchorZ;
            float distance = magnitude(x, y, z);
            if (distance > .0001f) {
                float ratio = length / distance;
                setRelative(x * ratio, y * ratio, z * ratio);
            } else {
                setRelative(targetX * length, targetY * length, targetZ * length);
            }
        }

        private boolean projectSegment(Capsule shape) {
            if (!shape.overlapsLink(anchorX, anchorY, anchorZ, tipX, tipY, tipZ, radius)) return false;
            float ux = tipX - anchorX, uy = tipY - anchorY, uz = tipZ - anchorZ;
            float px = anchorX - shape.x, py = anchorY - shape.y, pz = anchorZ - shape.z;
            float lengthSquared = length * length;
            float along = dot(ux, uy, uz, px, py, pz);
            float linkFraction = clamp(-along / lengthSquared, 0f, 1f);
            float bodyFraction = 0f;
            if (shape.inverseLengthSquared > 0f) {
                float cross = dot(ux, uy, uz, shape.dx, shape.dy, shape.dz);
                float bodyOffset = dot(px, py, pz, shape.dx, shape.dy, shape.dz);
                float perpendicular = lengthSquared - cross * cross * shape.inverseLengthSquared;
                if (perpendicular > lengthSquared * .0001f) {
                    linkFraction = clamp((cross * bodyOffset * shape.inverseLengthSquared - along) / perpendicular,
                            0f, 1f);
                }
                bodyFraction = clamp((cross * linkFraction + bodyOffset) * shape.inverseLengthSquared, 0f, 1f);
                linkFraction = clamp((cross * bodyFraction - along) / lengthSquared, 0f, 1f);
            }
            float x = shape.dx * bodyFraction - px;
            float y = shape.dy * bodyFraction - py;
            float z = shape.dz * bodyFraction - pz;
            float ax = ux * linkFraction - x, ay = uy * linkFraction - y, az = uz * linkFraction - z;
            float clearance = radius + shape.radius;
            float clearanceSquared = clearance * clearance;
            if (dot(ax, ay, az, ax, ay, az) >= clearanceSquared - EPSILON) return false;
            float distanceSquared = dot(x, y, z, x, y, z);
            if (distanceSquared <= clearanceSquared + EPSILON) {
                // A pinned root may begin inside a proxy. Keep its tip on the closest exterior.
                return projectCapsule(shape);
            }
            float distance = (float) Math.sqrt(distanceSquared);
            float tangentSquared = distanceSquared - clearanceSquared;
            // The permissible ray is tangent to the sphere when the contact is inside the link.
            float limit = tangentSquared < lengthSquared
                    ? length * (float) Math.sqrt(tangentSquared) / distance
                    : (lengthSquared + tangentSquared) / (2f * distance);
            return clipPlane(x / distance, y / distance, z / distance, limit);
        }

        private boolean projectCapsule(Capsule shape) {
            if (!shape.near(tipX, tipY, tipZ, radius)) return false;
            float fraction = shape.inverseLengthSquared == 0f ? 0f
                    : clamp(dot(tipX - shape.x, tipY - shape.y, tipZ - shape.z,
                    shape.dx, shape.dy, shape.dz) * shape.inverseLengthSquared, 0f, 1f);
            float cx = shape.x + shape.dx * fraction;
            float cy = shape.y + shape.dy * fraction;
            float cz = shape.z + shape.dz * fraction;
            float clearance = radius + shape.radius;
            float tx = tipX - cx, ty = tipY - cy, tz = tipZ - cz;
            if (dot(tx, ty, tz, tx, ty, tz) >= clearance * clearance) return false;
            if (fraction > 0f && fraction < 1f && projectCylinder(shape, clearance)) return true;
            float x = cx - anchorX, y = cy - anchorY, z = cz - anchorZ;
            float distance = magnitude(x, y, z);
            if (distance < .0001f) return false;
            // Intersection of the fixed-length sphere and the nearest collider sphere.
            float plane = (length * length + distance * distance - clearance * clearance) / (2f * distance);
            return clipPlane(x / distance, y / distance, z / distance, plane);
        }

        private boolean projectCylinder(Capsule shape, float clearance) {
            float ax = shape.axisX, ay = shape.axisY, az = shape.axisZ;
            float x = shape.x - anchorX, y = shape.y - anchorY, z = shape.z - anchorZ;
            float offset = dot(x, y, z, ax, ay, az);
            x -= ax * offset;
            y -= ay * offset;
            z -= az * offset;
            float distance = magnitude(x, y, z);
            if (distance < .0001f) return false;
            float nx = x / distance, ny = y / distance, nz = z / distance;
            float tx = ay * nz - az * ny, ty = az * nx - ax * nz, tz = ax * ny - ay * nx;
            float dx = tipX - anchorX, dy = tipY - anchorY, dz = tipZ - anchorZ;
            float axial = dot(dx, dy, dz, ax, ay, az);
            float minRadial = clamp(clearance - distance, 0f, length);
            float maxAxial = (float) Math.sqrt(Math.max(0, length * length - minRadial * minRadial));
            axial = clamp(axial, -maxAxial, maxAxial);
            float radialSquared = Math.max(0f, length * length - axial * axial);
            float radial = (float) Math.sqrt(radialSquared);
            if (radial < .0001f) return false;
            float normal = clamp((radialSquared + distance * distance - clearance * clearance)
                    / (2f * distance), -radial, radial);
            float tangent = Math.copySign((float) Math.sqrt(Math.max(0f, radialSquared - normal * normal)),
                    dot(dx, dy, dz, tx, ty, tz));
            setRelative(ax * axial + nx * normal + tx * tangent, ay * axial + ny * normal + ty * tangent,
                    az * axial + nz * normal + tz * tangent);
            return true;
        }

        private boolean projectLedge(Surface box) {
            float left = box.minX - surfaceRadius, right = box.maxX + surfaceRadius;
            float back = box.minZ - surfaceRadius, front = box.maxZ + surfaceRadius, top = box.top + surfaceRadius;
            if (tipY >= top || tipX <= left || tipX >= right || tipZ <= back || tipZ >= front) return false;
            float side = Math.min(Math.min(tipX - left, right - tipX), Math.min(tipZ - back, front - tipZ));
            if (previousY >= top || top - tipY <= side) {
                return clipPlane(0, -1, 0, anchorY - top);
            }
            if (tipX - left == side) return clipPlane(1, 0, 0, left - anchorX);
            if (right - tipX == side) return clipPlane(-1, 0, 0, anchorX - right);
            if (tipZ - back == side) return clipPlane(0, 0, 1, back - anchorZ);
            return clipPlane(0, 0, -1, anchorZ - front);
        }

        private boolean clipPlane(float nx, float ny, float nz, float limit) {
            float x = tipX - anchorX, y = tipY - anchorY, z = tipZ - anchorZ;
            float depth = dot(x, y, z, nx, ny, nz);
            limit = Math.max(-length, limit);
            if (depth <= limit + .00002f) return false;
            float tx = x - nx * depth, ty = y - ny * depth, tz = z - nz * depth;
            float tangentLength = magnitude(tx, ty, tz);
            if (tangentLength < .0001f) {
                // A head-on hit still needs a stable direction along the collider surface.
                tx = Math.abs(ny) < .9f ? -nz : 0f;
                ty = Math.abs(ny) < .9f ? 0f : nz;
                tz = Math.abs(ny) < .9f ? nx : -ny;
                tangentLength = magnitude(tx, ty, tz);
            }
            float ringRadius = (float) Math.sqrt(Math.max(0, length * length - limit * limit));
            float ratio = ringRadius / tangentLength;
            setRelative(nx * limit + tx * ratio, ny * limit + ty * ratio, nz * limit + tz * ratio);
            return true;
        }

        private void setRelative(float x, float y, float z) {
            tipX = anchorX + x;
            tipY = anchorY + y;
            tipZ = anchorZ + z;
        }
    }

    static float dot(float x, float y, float z, float a, float b, float c) {
        return x * a + y * b + z * c;
    }

    static float magnitude(float x, float y, float z) {
        return (float) Math.sqrt(dot(x, y, z, x, y, z));
    }

    static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float lerp(float from, float to, float amount) {
        return from + (to - from) * amount;
    }
}
