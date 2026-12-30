package com.duplayer.app.ui.glass

/**
 * iOS 27 边缘折射 AGSL：只在控件边缘 8~12dp 环带内弯折，中间区域几乎平直。
 * uniform 对齐 Apple Icon Composer 三维度：Refraction / Specular / Translucency。
 */
object EdgeLensShader {
    /**
     * uBackdrop   : 真实背景采样 shader（BackdropSampler 的降采样位图，坐标已按屏幕像素缩放）
     * uOffset     : 本控件在根视图中的位置 (x,y)，用于把局部坐标换算成背景坐标
     * uSize       : 控件像素尺寸 (w,h)
     * uRadius     : 圆角半径 px
     * uEdgeBand   : 折射环带宽度 px (8~12dp)
     * uRefraction : 折射高度 px (10dp)
     * uDepth      : 深度效果 px (8dp)
     * uChroma     : 色散 UV 偏移 (<= 0.004)
     * uIntensity  : 通透度 [0,1]
     */
    const val AGSL = """
        uniform shader uBackdrop;
        uniform float2 uSize;
        uniform float2 uOffset;
        uniform float uRadius;
        uniform float uEdgeBand;
        uniform float uRefraction;
        uniform float uDepth;
        uniform float uChroma;
        uniform float uIntensity;

        half4 main(float2 pos) {
            float2 c = uSize * 0.5;
            float2 p = pos - c;
            float2 q = abs(p) - (c - float2(uRadius));
            // 圆角矩形 SDF：内部为负，边缘为 0
            float sdf = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uRadius;
            // 仅边缘环带 = 1，中心 = 0（iOS 27 按需折射）
            float band = 1.0 - smoothstep(0.0, uEdgeBand, -sdf);
            band = clamp(band, 0.0, 1.0);
            float2 n = normalize(p + float2(0.0001));
            float2 off = n * uRefraction * band * (uDepth / max(uSize.x, 1.0)) * uIntensity;
            // 局部坐标 → 背景（屏幕）坐标；uBackdrop 的 BitmapShader 已按降采样倍率缩放
            float2 sp = pos + uOffset;
            float2 lo = uOffset;
            float2 hi = uOffset + uSize - float2(1.0);
            float2 uv = clamp(sp + off, lo, hi);
            // 色散：仅折射环带内出现极轻红蓝边，intensity 拉满也不溢出控件
            float ca = uChroma * band * uIntensity;
            half r = uBackdrop.eval(clamp(uv + float2(ca, 0.0), lo, hi)).r;
            half g = uBackdrop.eval(uv).g;
            half b = uBackdrop.eval(clamp(uv - float2(ca, 0.0), lo, hi)).b;
            half4 src = uBackdrop.eval(uv);
            // 只让真实背景参与折射，透明度留给上层的 tint / 高光控制
            return half4(r, g, b, src.a);
        }
    """
}
