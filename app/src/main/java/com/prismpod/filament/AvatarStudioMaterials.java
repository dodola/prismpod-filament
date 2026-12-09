package com.prismpod.filament;

import com.google.android.filament.Engine;
import com.google.android.filament.Material;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.gltfio.MaterialProvider;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Supplies the lightweight studio shader for simple VRM materials on mobile GPUs. */
final class AvatarStudioMaterials implements MaterialProvider {
    static final String PREFIX = "VRM studio: ";
    static final String FIBER = PREFIX + "fiber/";
    static final String VISIBLE_FIBER = PREFIX + "fiber-visibility/";
    static final String WARDROBE = PREFIX + "wardrobe/";
    static final String RIBBON = PREFIX + "ribbon/";
    static final String BLOUSE = PREFIX + "blouse/";
    static final String STANDARD = PREFIX + "standard/";
    static final String[] SURFACE_SUFFIXES = {"", "-fiber", "-wardrobe", "-ribbon", "-blouse"};
    static final String[] ALPHA_MODES = {"opaque", "masked", "transparent"};
    private final Engine engine;
    private final MaterialProvider fallback;
    private final Material[] variants;

    AvatarStudioMaterials(Engine engine, MaterialProvider fallback, ByteBuffer[] packages) {
        this.engine = engine;
        this.fallback = fallback;
        variants = new Material[packages.length];
        try {
            for (int i = 0; i < variants.length; i++) {
                ByteBuffer shader = packages[i];
                variants[i] = new Material.Builder().payload(shader, shader.remaining()).build(engine);
            }
        } catch (RuntimeException error) {
            destroyVariants();
            throw error;
        }
    }

    @Override
    public MaterialInstance createMaterialInstance(MaterialKey key, int[] uvMap, String label, String extras) {
        if (!supports(key, label)) return fallback.createMaterialInstance(key, uvMap, label, extras);
        MaterialInstance instance = getMaterial(key, uvMap, label).createInstance(label);
        instance.setDoubleSided(key.doubleSided);
        instance.setCullingMode(key.doubleSided ? Material.CullingMode.NONE : Material.CullingMode.BACK);
        if (key.doubleSided && key.alphaMode == 2) {
            instance.setTransparencyMode(Material.TransparencyMode.TWO_PASSES_TWO_SIDES);
        }
        String name = label.substring(label.indexOf('/', PREFIX.length()) + 1);
        float fill = name.contains("skin") || name.contains("face")
                || "4.zaishitsu7".equals(name) || "6.zaishitsu9".equals(name) ? .30f : 0f;
        float r = 1f, g = 1f, b = 1f;
        if (name.startsWith("raki_skin_")) {
            r = 1.30f; g = 1.19f; b = 1.105f;
        } else if (name.equals("21.face")) {
            r = 1.22f; g = 1.17f; b = 1.085f;
        } else if (name.equals("9.zaishitsu12") || name.equals("10.zaishitsu13")) {
            r = 1.09f; g = 1.13f; b = 1.12f;
        }
        instance.setParameter("diffuseResponse", r, g, b, fill);
        if (label.startsWith(FIBER) || label.startsWith(VISIBLE_FIBER)) {
            instance.setParameter("fiberVisibility", label.startsWith(VISIBLE_FIBER) ? 1f : 0f);
        }
        if (label.startsWith(RIBBON)) {
            boolean longTail = name.equals("11.zaishitsu14") || name.equals("15.zaishitsu18");
            instance.setParameter("ribbonReflectance", longTail ? .245f : .51f);
        }
        return instance;
    }

    @Override
    public Material getMaterial(MaterialKey key, int[] uvMap, String label) {
        if (!supports(key, label)) return fallback.getMaterial(key, uvMap, label);
        key.constrainMaterial(uvMap);
        int surface = 0;
        if (label.startsWith(FIBER) || label.startsWith(VISIBLE_FIBER)) surface = 1;
        else if (label.startsWith(WARDROBE)) surface = 2;
        else if (label.startsWith(RIBBON)) surface = 3;
        else if (label.startsWith(BLOUSE)) surface = 4;
        int group = surface * 2 + (key.hasNormalTexture ? 1 : 0);
        return variants[group * ALPHA_MODES.length + key.alphaMode];
    }

    private boolean supports(MaterialKey key, String label) {
        return label != null && label.startsWith(PREFIX) && !key.unlit && !key.enableDiagnostics
                && key.alphaMode >= 0 && key.alphaMode < ALPHA_MODES.length
                && key.hasBaseColorTexture && key.baseColorUV == 0 && !key.hasTextureTransforms
                && (!key.hasNormalTexture || key.normalUV == 0) && !key.hasMetallicRoughnessTexture
                && !key.hasOcclusionTexture && !key.hasEmissiveTexture
                && !key.useSpecularGlossiness && !key.hasClearCoat && !key.hasSheen && !key.hasTransmission;
    }

    @Override
    public Material[] getMaterials() {
        Material[] stock = fallback.getMaterials();
        Material[] all = Arrays.copyOf(stock, stock.length + variants.length);
        System.arraycopy(variants, 0, all, stock.length, variants.length);
        return all;
    }

    @Override
    public boolean needsDummyData(int attribute) {
        return fallback.needsDummyData(attribute);
    }

    @Override
    public void destroyMaterials() {
        destroyVariants();
        fallback.destroyMaterials();
    }

    private void destroyVariants() {
        for (Material variant : variants) {
            if (variant != null) engine.destroyMaterial(variant);
        }
        Arrays.fill(variants, null);
    }

    @Override
    public void destroy() {
        fallback.destroy();
    }
}
