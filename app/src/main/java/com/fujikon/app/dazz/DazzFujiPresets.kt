package com.fujikon.app.dazz

import com.fujikon.app.data.EditAdjustments
import com.fujikon.app.data.LocalAdjustments
import com.fujikon.app.data.LocalLayer
import com.fujikon.app.data.LocalMask
import com.fujikon.app.data.LocalParams
import com.fujikon.app.data.PortraitRetouch
import com.fujikon.app.data.PortraitStyle
import com.fujikon.app.data.Preset
import com.fujikon.app.ncp.BaseProfiles
import com.fujikon.app.ncp.ColorGrading
import com.fujikon.app.ncp.PictureControl
import com.fujikon.app.ncp.PictureControlFormat

/**
 * Dazz 相机里最受欢迎的几款「富士胶片」相机风格，按用户提供的 Dazz 成片样张
 * 反推色调指纹 + 富士官方胶片模拟色彩科学设计。
 *
 * 真正的对标实现（1.6.65 重做）：
 *  - 胶片模拟的本质是一张 RGB→RGB 的 3D 色彩映射。1D 逐通道曲线在数学上无法
 *    表达「阴影青绿 / 高光洋红」这种随亮度耦合的色相分离，所以旧版三款参数
 *    几乎重合、套用后「相差无几」；而把青影全局铺满又让肤色发脏。
 *  - 现改为每款一张 33³ 3D LUT（[DazzFilmLut]），把「保色影调 S 曲线 + 随亮度
 *    色相分离 + 全局色温 + 饱和度 + 肤色保护」一次烘进映射。逐像素只剩固定的
 *    三线性插值，套用/导出接近无滤镜速度。
 *  - 三款差异落在环境色与影调，而非肤色：FXN R 经典负片（青影洋红高光、低饱和
 *    高对比）、Classic U（80s 冷调蓝绿、红色敏感、浓郁）、Nostalgic Neg（琥珀
 *    高光 + 深蓝阴影、柔和低对比）。肤色区域三款都做保护，保持清透通透。
 *
 * 1.6.69 新增理光负片 OFM R：与三款富士是两种审美——寡淡、低饱和、褪色抬黑、
 * 中性偏暖浅黄，是 Dazz 近期最火的理光 GR 平替。同样烘成 33³ 3D LUT，套用/导出
 * 与三款一致的速度。
 *
 * 1.6.73 新增胶片直闪人像 Flash：强 S 曲线（压黑提白、中间调下沉）、青绿阴影 +
 * 暖奶油高光、肤色强保护且暖粉通透，叠加轻暗角与颗粒还原直闪质感。同样烘成
 * 33³ 3D LUT。
 *
 * 1.6.74 直闪人像升级为「主体感知」：在 3D LUT 影调之外，挂一层「选择主体」
 * 局部蒙版（[LocalMask.SubjectMask]，走端上 AI 语义分割、带指纹缓存），对识别
 * 出的主体叠加闪光/反光板提亮（brightness + highlights + shadows），并在同一
 * 选区内做人像美颜（磨皮/美白/红润/立体）。背景保持 LUT 的压黑直闪影调，主体
 * 从背景中被「打亮」跳出——正是直闪人像的灵魂。预览与导出共用同一套蒙版管线。
 *
 * 诚实边界：没有原图—成片配对，无法逐像素反推 Dazz 的内部 LUT；这里复刻的是
 * 样张呈现的风格指纹 + 富士公开色彩科学，属风格接近而非像素级移植。
 */
object DazzFujiPresets {

    const val SOURCE_NAME = "Dazz 富士"

    /** 1.6.65 用新前缀让覆盖安装的用户退役旧 dazz2:/dazz: 并补入 3D LUT 新效果。 */
    private const val HASH_PREFIX = "dazz3:"
    /** 1.6.74 直闪人像配方升级（主体闪光 + 美颜）的版本后缀，触发老用户原地升级。 */
    const val FLASH_HASH_V2 = HASH_PREFIX + "film_flash_portrait_v2"

    private data class Spec(
        val slug: String,
        val name: String,
        val description: String,
        val filmLook: Int,
        val grain: Float,
        /** 暗角强度（0..100，正值压暗四角），用于模拟闪光随距离衰减。 */
        val vignette: Float = 0f,
        /**
         * 1.6.74：是否叠加「主体闪光 + 人像美颜」局部蒙版。仅直闪人像为 true。
         * contentHash 用 [contentHashOf] 中的版本后缀区分，触发老用户升级。
         */
        val subjectFlash: Boolean = false
    )

    private val SPECS: List<Spec> = listOf(
        Spec(
            slug = "fxn_r_classic_neg",
            name = "FXN R · 经典负片",
            description = "Dazz 最火的富士平替（FXN R / Classic Negative）：青绿阴影配洋红暖高光，低饱和、高对比，通透有胶片颗粒。适合街拍、绿植、美食与日常随拍。",
            filmLook = DazzFilmLut.LOOK_FXN_R,
            grain = 12f
        ),
        Spec(
            slug = "classic_u_superia400",
            name = "Classic U · 冷调胶片",
            description = "Dazz Classic U，80 年代胶片韵味：整体偏冷、蓝绿调明显，红色敏感、色彩浓郁，颗粒扎实。适合阳光下的户外人像与色彩丰富的场景。",
            filmLook = DazzFilmLut.LOOK_CLASSIC_U,
            grain = 14f
        ),
        Spec(
            slug = "nostalgic_neg",
            name = "Nostalgic Neg · 怀旧负片",
            description = "富士 Nostalgic Neg 风格：琥珀色高光 + 深蓝阴影，柔和低对比但色彩浓郁，家庭相册式暖调记忆感。适合旅行、聚会与人像。",
            filmLook = DazzFilmLut.LOOK_NOSTALGIC_NEG,
            grain = 10f
        ),
        Spec(
            slug = "ofm_r_ricoh_neg",
            name = "OFM R · 理光负片",
            description = "Dazz 近期最火的理光 GR 平替（OFM R）：低饱和、低对比、轻微褪色抬黑，中性偏暖的浅黄调，过渡柔和自带氛围感。适合日常随拍、街景建筑、静物与暖色室内。",
            filmLook = DazzFilmLut.LOOK_OFM_R,
            grain = 8f
        ),
        Spec(
            slug = "film_flash_portrait",
            name = "Flash · 胶片直闪人像",
            description = "复古胶片直闪人像：AI 识别主体后叠加快闪/反光板般提亮与自动人像美颜（磨皮、美白、红润、立体），主体通透暖粉从压黑背景中跳出；阴影带青绿、高光暖奶油白，轻暗角与细颗粒还原 90 年代傻瓜相机直闪质感。适合夜间、室内弱光与聚会人像。",
            filmLook = DazzFilmLut.LOOK_FLASH_PORTRAIT,
            grain = 14f,
            vignette = 28f,
            subjectFlash = true
        )
    )

    fun all(): List<Preset> = SPECS.map { it.toPreset() }

    /**
     * 1.6.74 主体闪光 + 人像美颜图层。
     *
     * 用「选择主体」蒙版（走端上 AI 语义分割、带分辨率无关指纹缓存）把效果严格
     * 限制在人像主体上，背景保持 3D LUT 的压黑直闪影调。图层的影调参数模拟闪光
     * 灯/反光板打亮主体：[LocalParams.brightness] 整体提亮、[LocalParams.highlights]
     * 强化高光（额头/鼻梁）、[LocalParams.shadows] 轻微抬起暗部、暖调 [LocalParams.temperature]
     * 让肤色暖粉。同一图层的 [PortraitRetouch] 在 grade 前对选区内皮肤做磨皮/美白/
     * 红润/立体——渲染器只对 SubjectMask 图层执行局部美颜（见 LocalMaskRenderer）。
     */
    private fun subjectFlashLayer(): LocalLayer = LocalLayer(
        id = "dazz_subject_flash",
        name = "主体闪光",
        mask = LocalMask.SubjectMask(
            seedX = 0.5f, seedY = 0.42f, // 人像面部通常在上半部
            tolerance = 0.62f, feather = 0.55f
        ),
        params = LocalParams(
            brightness = 34f,   // 闪光/反光板主体提亮（渲染器 ×0.60 → +20 档）
            highlights = 26f,   // 高光加强，模拟闪光打在额头鼻梁
            shadows = 10f,      // 暗部轻抬，避免闪光后死黑
            contrast = 6f,      // 主体更立体
            saturation = 8f,    // 肤色更通透
            temperature = 10f   // 轻微暖调，配合暖粉肤色
        ),
        strength = 92f,
        portrait = PortraitRetouch(
            style = PortraitStyle.CREAM.id,
            smooth = 46f, whiten = 30f, blush = 16f, contour = 12f
        )
    )

    private fun Spec.contentHashOf(): String =
        if (subjectFlash) FLASH_HASH_V2 else HASH_PREFIX + slug

    private fun Spec.toPreset(): Preset {
        // curve 必须为 null：3D LUT 已含保色影调曲线，避免 1D 路径二次施加。
        val control = PictureControl(
            format = PictureControlFormat.NP3,
            version = "dazz3",
            name = name,
            baseProfile = BaseProfiles.NEUTRAL,
            baseProfileName = BaseProfiles.nameOf(BaseProfiles.NEUTRAL),
            curve = null,
            colorBlender = emptyList(),
            colorGrading = ColorGrading(),
            description = description
        )
        val adjustments = EditAdjustments(
            grain = grain,
            vignette = vignette,
            local = if (subjectFlash) LocalAdjustments(listOf(subjectFlashLayer())) else LocalAdjustments.Neutral
        )
        return Preset.from(
            control = control,
            id = "",
            fileName = "",
            fileSize = 0,
            isSample = false,
            contentHash = contentHashOf(),
            sourceName = SOURCE_NAME
        ).copy(
            name = name,
            filmLook = filmLook,
            adjustments = adjustments
        )
    }
}

/** 与官方云创 / nikonpc 等内置一起播种进预置列表。 */
fun builtInDazzFujiPresets(): List<Preset> = DazzFujiPresets.all()
