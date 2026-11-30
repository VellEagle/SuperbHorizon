package com.velleagle.superbhorizons.client;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.velleagle.superbhorizons.Config;
import com.velleagle.superbhorizons.SuperbHorizons;
import com.velleagle.superbhorizons.network.GhostAnimation;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import org.joml.Matrix4fStack;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;

/**
 * ゴーストモデルの描画。
 *
 * ■ 描き分け
 *  ・読み込み済みの地形の中 (Minecraft が普通に地形を描いている範囲) のゴースト
 *      → こちらの画面に、本物の車両と同じように描きます (このクラス)。
 *        地形の裏には 1 ピクセル単位で正しく隠れ、明るさもその場所の実際の明るさです。
 *  ・それより遠く (DH の LOD 地形の範囲) のゴースト
 *      dhModel (既定) : Distant Horizons のバッファへ直接描きます (DhModelRenderer)。
 *                       LOD 地形との前後関係は GPU が処理します。
 *      model          : こちらの画面に描きます (DH が入っていない場合も自動的にこちら)。
 *                       DH の LOD 地形の裏には隠れません。
 *
 * ■ 座標変換について
 * 遅い描画段階では、直前の処理 (Distant Horizons の LOD 描画、天候描画など) が
 * RenderSystem のモデルビュー行列に変換を残していることがあります。
 * そのため、モデルビュー行列を一時的にリセットし、
 * カメラの位置と角度から座標変換を自前で組み立てて描画します。
 *
 * ■ 負荷対策
 *  - 遠方のゴーストの明るさは固定値 (未読み込みチャンクの光源取得はキャッシュミスで重くなるため)。
 *    「屋外で空の光だけを受けている状態」に固定しているので、昼夜の明るさには追従します。
 *    読み込み済みの地形の中では、本物の車両と同じくその場所の明るさを使います。
 *  - 影の描画は無効化 (影はワールドのブロックを参照するため)
 *  - 本物のエンティティが描かれている場合は描画しない (二重描画の防止)
 */
@EventBusSubscriber(modid = SuperbHorizons.MODID, value = Dist.CLIENT)
public class GhostRenderer {

    /**
     * ゴーストに使う明るさ。
     *
     * 「ブロックの光 0、空の光 15」= 屋外で空の下にいる状態に固定します。
     * 空の光は時間帯に合わせて Minecraft (やシェーダー) が暗くするので、
     * 昼は明るく、夜は周りの地形と同じように暗くなります。
     * 固定値なので、その場の明るさを調べる負荷はかかりません。
     */
    public static final int GHOST_LIGHT = LightTexture.pack(0, 15);

    /**
     * DH のバッファへ直接描く方式 (dhModel) を使うか。
     * DH が入っていて、ghostStyle が model 以外なら true です。
     */
    public static boolean useDhModel() {
        if (!ModList.get().isLoaded("distanthorizons")) return false;
        return !Config.GHOST_STYLE.get().trim().equalsIgnoreCase("model");
    }

    /**
     * ゴーストの位置が「Minecraft が普通に地形を描いている範囲」(読み込み済みのチャンク) の中か。
     *
     * この範囲の地形は Minecraft 自身が描いていて、Distant Horizons は LOD を描きません
     * (境目付近では DH の描画を薄くして消します)。そのため、ここにいるゴーストを DH の画面に描くと、
     * 地形の裏に正しく隠れず、少し動いただけで丸ごと消えたりします。
     * この範囲のゴーストは、本物の車両と同じく通常の描画で描きます (地形による隠れ方も明るさも本物と同じ)。
     * 判定には最新の受信位置を使います (DH 側と通常の描画側で、同じフレームの判定が必ず一致するように)。
     */
    public static boolean insideLoadedTerrain(ClientLevel level, GhostVehicle ghost, Vec3 cam) {
        int cx = Mth.floor(ghost.x) >> 4;
        int cz = Mth.floor(ghost.z) >> 4;
        if (!level.getChunkSource().hasChunk(cx, cz)) return false;
        // 描画距離の一番外側のチャンクは描かれないことがあるため、1 チャンク内側までにします
        double range = Math.max(0, Minecraft.getInstance().options.getEffectiveRenderDistance() - 1) * 16.0;
        double dx = ghost.x - cam.x, dz = ghost.z - cam.z;
        if (dx * dx + dz * dz > range * range) return false;
        // 描画距離の中でも、Minecraft がまだその場所の地形を描いていない (DH の LOD で埋めている) ことがあります
        // (2026/10/15 のデバッグで確認)。その場合は LOD の裏に隠れるよう、DH 側で描きます。
        return sectionCompiled(net.minecraft.core.BlockPos.containing(ghost.x, ghost.y + 1.0, ghost.z));
    }

    // ---- Distant Horizons の「バニラ地形を LOD になじませる処理」(vanillaFadeMode) ----
    //
    // DH は描画距離の境目が自然に見えるよう、Minecraft が描いた画面を、カメラからの「直線距離」に応じて
    // LOD の画面へ置き換えます (DH の設定 vanillaFadeMode。初期値 DOUBLE_PASS)。
    // このとき地形だけでなく、本物の車両エンティティも一緒に LOD の画面へ置き換わって見えなくなります。
    // (2026/10/15: 高所から見下ろすと、本物の車両が描かれているのに見えない「空白地帯」ができる原因)
    // そこで、この距離より遠い車両は本物が描かれていても DH の画面にゴーストを描きます。
    // DH の画面に描いたゴーストは置き換え後の画面に残るので、本物 → ゴーストへ自然に切り替わります。

    /** DH の内部の計算 (RenderUtil.getNearClipPlaneInBlocks) を呼び出すためのメソッド。見つからなければ null */
    private static java.lang.reflect.Method dhNearClipMethod;
    private static boolean dhNearClipLookedUp;

    /**
     * DH が Minecraft の画面を LOD へ置き換え始める距離 (カメラからの直線距離、ブロック)。
     * DH 3.3.3 の計算式: 開始 = (近くの切り取り距離 + 16) × 1.5、完全に置き換わるのは × 1.9。
     */
    public static double dhFadeStartDistance() {
        float near = -1f;
        if (!dhNearClipLookedUp) {
            dhNearClipLookedUp = true;
            try {
                Class<?> c = Class.forName("com.seibel.distanthorizons.core.util.RenderUtil",
                        false, GhostRenderer.class.getClassLoader());
                dhNearClipMethod = c.getMethod("getNearClipPlaneInBlocks");
            } catch (Throwable ignored) {
                dhNearClipMethod = null;
            }
        }
        if (dhNearClipMethod != null) {
            try {
                near = ((Number) dhNearClipMethod.invoke(null)).floatValue();
            } catch (Throwable e) {
                dhNearClipMethod = null;   // 以後は自前の計算に切り替えます
            }
        }
        if (!(near > 0f)) near = estimateDhNearClip();
        return (near + 16.0) * 1.5;
    }

    /** DH の内部を呼び出せなかったときの代わりの計算 (DH 3.3.3 の自動設定と同じ式) */
    private static float estimateDhNearClip() {
        Minecraft mc = Minecraft.getInstance();
        int rd = mc.options.getEffectiveRenderDistance();
        float factor = rd <= 2 ? 0.2f : rd <= 4 ? 0.3f : rd <= 6 ? 0.6f : rd <= 10 ? 0.8f : 0.9f;
        float blocks = Math.max(1f, rd * 16f * factor);
        double w = Math.max(1, mc.getWindow().getWidth());
        double h = Math.max(1, mc.getWindow().getHeight());
        double aspect = w / h;
        double tan = Math.tan(Math.toRadians(70.0) / 2.0);
        return (float) (blocks / Math.sqrt(1.0 + tan * tan * (aspect * aspect + 1.0)));
    }

    /**
     * このゴーストの位置が、DH によって Minecraft の画面が LOD へ置き換えられる距離にあるか。
     * true のとき、本物の車両は (描かれていても) 見えなくなっているので、ゴーストを DH の画面に描きます。
     * 判定には最新の受信位置を使います (DH 側と通常の描画側で、同じフレームの判定が必ず一致するように)。
     */
    /**
     * ゴーストの位置が、Minecraft の描画距離 (横方向) の中か。
     *
     * DH はこの範囲には LOD 地形を描かないため、DH の奥行きには何も入っていません。
     * Simple Clouds などは DH の奥行きを見て雲や霧を描くので、この範囲のゴーストを
     * 他の Mod より先に DH の奥行きへ描き込むと、雲がゴーストの形にくり抜かれてしまいます。
     * DhModelRenderer の「先の組 / 後の組」の振り分けに使います。
     *
     * 地形の読み込み・準備の状態 (insideLoadedTerrain) は、Embeddium などの描画最適化 Mod や
     * カメラの移動 (一度地上に降りてから上昇する等) で変わることがあるため、ここでは距離だけで判定します。
     */
    public static boolean insideVanillaRange(GhostVehicle ghost, Vec3 cam) {
        double range = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0;
        double dx = ghost.x - cam.x, dz = ghost.z - cam.z;
        return dx * dx + dz * dz <= range * range;
    }

    /**
     * 本物の車両の描画を取りやめるべきか (LevelRendererMixin から、本物を描く直前に呼ばれます)。
     *
     * DH が画面を LOD へ置き換える距離にある車両は、ゴーストを DH の画面に描いています。
     * このとき本物も描かれていると、本物とゴーストが同じ位置に重なり、
     * DH や Simple Clouds の合成で「車両とその周り (茂みなど) だけが雲を貫通して見える」状態になりました
     * (2026/11/01: 一度地上に降りて本物が描かれるようになってから、再び雲の上へ上昇すると発生。
     *  ワールドに入った直後は本物が描かれていないため発生しない)。
     * そこで、ゴーストを DH の画面に描いた車両は、置き換えの距離にある間だけ本物を描きません。
     * 置き換えの距離より近づけば、本物が描かれてゴーストは消えます (従来どおり)。
     */
    public static boolean hideRealBecauseGhostInDh(Entity entity, double camX, double camY, double camZ) {
        if (!Config.RENDER_GHOSTS.get() || !useDhModel()) return false;
        if (debugBesideReal()) return false;   // 【デバッグ用】並べて表示するときは、本物も必ず描きます
        GhostVehicle ghost = GhostVehicleStore.get(entity.getId());
        if (ghost == null || ghost.projectile) return false;
        if (!DhModelRenderer.renderedLastFrame().contains(entity.getId())) return false;
        boolean hide = inDhFadeZone(ghost, new Vec3(camX, camY, camZ));
        return hide;
    }

    /**
     * 通常モデルで描くときに、旧方式 (車両の位置をモデルビュー行列の側に入れる) を使うか。
     * 旧方式はシェーダー使用時に「黒い三角」(砲身などが空へ引き伸ばされる) を出すため、
     * SBW の簡略モデルを止める仕組み (SbwLodBypass) が使えるなら常にそちらを使い、
     * 使えない場合もシェーダー使用時は旧方式を使いません (遠くでは簡略モデルになります)。
     */
    static boolean legacyFullDetail() {
        return !SbwLodBypass.available() && !ShaderDhOcclusion.isShaderPackInUse();
    }

    /** 【デバッグ用】本物の車両の横にゴーストを並べて表示する機能が有効か (Config.DEBUG_GHOST_BESIDE_REAL) */
    public static boolean debugBesideReal() {
        return Config.DEBUG_GHOST_BESIDE_REAL.get();
    }

    /** 【デバッグ用】このゴーストを本物の横に並べて表示するか (発射体は対象外) */
    public static boolean debugBeside(GhostVehicle ghost) {
        return !ghost.projectile && debugBesideReal();
    }

    /**
     * 【デバッグ用】ゴーストを本物の「右横」へずらす量 (X 方向、ブロック)。機能が無効、または発射体なら 0。
     * 車体の向き yRot を基準にするので、車両がどちらを向いていても必ず右側になります。
     * (Minecraft の向き: yRot = 0 で南 (Z+) を向き、そのときの右手側は西 (X-) です)
     */
    public static double debugSideX(GhostVehicle ghost, ClientLevel level, float yRot) {
        double d = debugSideDistance(ghost, level);
        return d == 0.0D ? 0.0D : -Math.cos(Math.toRadians(yRot)) * d;
    }

    /** 【デバッグ用】ゴーストを本物の「右横」へずらす量 (Z 方向、ブロック)。debugSideX を参照 */
    public static double debugSideZ(GhostVehicle ghost, ClientLevel level, float yRot) {
        double d = debugSideDistance(ghost, level);
        return d == 0.0D ? 0.0D : -Math.sin(Math.toRadians(yRot)) * d;
    }

    /** 【デバッグ用】本物の中心からゴーストの中心までの距離 = 車体の幅 + 設定のすき間 */
    private static double debugSideDistance(GhostVehicle ghost, ClientLevel level) {
        if (!debugBeside(ghost)) return 0.0D;
        double width = 0.0D;
        try {
            Entity dummy = ghost.getDummy(level);
            if (dummy != null) width = dummy.getBbWidth();
        } catch (Throwable ignored) {
        }
        return width + Config.DEBUG_GHOST_OFFSET.get();
    }

    /** Minecraft のモデルビュー行列 (カメラの向き。シェーダー使用時は視点の揺れも含む)。空を描いた直後に控えたもの */
    private static Matrix4f mcModelView;

    /**
     * 視点の揺れ (歩くときの揺れ・ダメージの揺れ) のうち、モデルビュー行列の側に入っている分を取り出します。
     *
     * ■ なぜ必要か (2026/11/29: 「歩くたびにゴーストが上下する」)
     * Oculus / Iris は、シェーダーで正しく計算できるように、視点の揺れを投影行列ではなく
     * モデルビュー行列の側へ移しています。これまでゴーストはカメラの向きだけからモデルビュー行列を
     * 組み立てていたため、この揺れが抜け落ち、地形だけが揺れてゴーストが上下に動いて見えていました。
     *
     * 戻り値 = (Minecraft のモデルビュー行列) × (カメラの向き)⁻¹。シェーダー無しでは、ほぼ「何もしない行列」です。
     * 取り出せない・値がおかしい場合は「何もしない行列」を返します。
     */
    public static Matrix4f viewBob(Camera camera, boolean shaderMode) {
        Matrix4f mv = shaderMode ? ShaderDhOcclusion.currentModelView() : null;
        if (mv == null) {
            mv = mcModelView == null ? null : new Matrix4f(mcModelView);
        }
        if (mv == null) {
            return new Matrix4f();
        }
        Matrix4f rotation = new Matrix4f()
                .rotation(Axis.XP.rotationDegrees(camera.getXRot()))
                .rotate(Axis.YP.rotationDegrees(camera.getYRot() + 180.0F));
        Matrix4f bob = mv.mul(rotation.invert());
        // 揺れは小さな回転と平行移動だけのはずです。大きくずれていたら (取り出した行列が別物) 使いません
        boolean sane = Math.abs(bob.m00() - 1) < 0.5F && Math.abs(bob.m11() - 1) < 0.5F && Math.abs(bob.m22() - 1) < 0.5F
                && Math.abs(bob.m30()) < 3F && Math.abs(bob.m31()) < 3F && Math.abs(bob.m32()) < 3F
                && Math.abs(bob.m03()) < 1e-3F && Math.abs(bob.m13()) < 1e-3F && Math.abs(bob.m23()) < 1e-3F
                && Math.abs(bob.m33() - 1) < 1e-3F;
        if (!sane) {
            return new Matrix4f();
        }
        return bob;
    }

    public static boolean inDhFadeZone(GhostVehicle ghost, Vec3 cam) {
        if (!ModList.get().isLoaded("distanthorizons")) return false;
        double d = dhFadeStartDistance();
        double dx = ghost.x - cam.x, dy = (ghost.y + 1.0) - cam.y, dz = ghost.z - cam.z;
        return dx * dx + dy * dy + dz * dz > d * d;
    }

    /**
     * 光の向き (車体の明るい面・暗い面の決まり方) を、ワールドの通常の設定にします。
     *
     * 1.21.1 では、Minecraft がワールド用の光の向きを設定するのは「地形を描き終えた後」です。
     * Distant Horizons はそれより前に LOD 地形 (とゴースト) を描くため、何もしないと
     * 前のフレームでインベントリのアイテムを描いたときの「GUI 用の光の向き」が残っていて、
     * ゴーストの明暗が反転して見えます。そこで描く直前に、Minecraft と同じ設定をし直します。
     */
    static void setupWorldLighting(ClientLevel level) {
        if (level.effects().constantAmbientLight()) {
            Lighting.setupNetherLevel();   // ネザーなど
        } else {
            Lighting.setupLevel();         // 通常のワールド
        }
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        // Distant Horizons の合成より後に描かないとゴーストが消えるため、天候描画の後に描きます
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            RealRenderTracker.endFrame();
            return;
        }
        // 画面の揺れ (歩くときの視点の揺れ) を含んだ Minecraft のモデルビュー行列を、空を描いた直後
        // (DH が LOD 地形を描き始める前) に控えておきます。viewBob が使います。
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_SKY) {
            try {
                mcModelView = new Matrix4f(event.getModelViewMatrix());
            } catch (Throwable ignored) {
            }
            return;
        }
        // 【デバッグ用】本物の横に並べるゴーストは、本物の車両と同じ段階 (エンティティを描いた直後) で描きます。
        // (天候の後に描くと、シェーダー使用時に半透明の物と同じ扱いになり、透けて見えるため)
        boolean entitiesStage = event.getStage() == RenderLevelStageEvent.Stage.AFTER_ENTITIES;
        if (entitiesStage) {
            if (!debugBesideReal()) return;
        } else if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_WEATHER) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) return;

        if (!entitiesStage) {
            // DH の各種フックを登録します。
            // ここより後で処理を打ち切ると、DH の行列やイベントが一切使えなくなるため、
            // 必ず最初に通してください。
            DhDepthTexture.init();
        }

        if (!Config.RENDER_GHOSTS.get()) return;

        // DH のバッファへ直接描く方式では、遠方 (LOD 地形の範囲) のゴーストは
        // DH のコピー直前イベントの中で描画済みです。ここでは読み込み済みの地形の中にいるゴーストだけを描きます。
        boolean dh = useDhModel();
        boolean fullDetail = Config.GHOST_FULL_DETAIL.get();

        var ghosts = GhostVehicleStore.all();

        if (ghosts.isEmpty()) return;

        int intervalMs = Config.UPDATE_INTERVAL.get() * 50; // 1 tick = 50ms
        Camera camera = event.getCamera();
        Vec3 cam = camera.getPosition();
        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        EntityRenderDispatcher dispatcher = mc.getEntityRenderDispatcher();

        // ---- 描画状態の準備 ----------------------------------------
        // 本物の車両などで、まだ描かれずに溜まっている分を、ここで先に描き切ります。
        // (2026/11/29: 「本物の車両のテクスチャだけが揺れる」の原因。
        //  この後でモデルビュー行列に視点の揺れを入れるため、溜まった分を後から描くと
        //  本物の車両に揺れが二重にかかっていました。シェーダー使用時は本物の車両の多くが溜められます)
        buffers.endBatch();
        // モデルビュー行列をリセットし、カメラの角度から座標変換を組み立て直します
        Matrix4fStack modelViewStack = RenderSystem.getModelViewStack();
        modelViewStack.pushMatrix();
        modelViewStack.identity();
        // 視点の揺れ (シェーダー使用時はモデルビュー行列の側にあります) を本物の車両と同じく入れます
        modelViewStack.mul(viewBob(camera, ShaderDhOcclusion.isShaderPackInUse()));
        // 1.21 の Minecraft と同じく、カメラの回転はモデルビュー行列の側に入れます。
        // (PoseStack 側に入れると、車体の向き (法線) と光の向きの基準がずれ、明暗がおかしくなります)
        modelViewStack.rotate(Axis.XP.rotationDegrees(camera.getXRot()));
        modelViewStack.rotate(Axis.YP.rotationDegrees(camera.getYRot() + 180.0F));
        RenderSystem.applyModelViewMatrix();

        PoseStack pose = new PoseStack();

        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(true);
        RenderSystem.disableBlend();
        dispatcher.setRenderShadow(false);
        setupWorldLighting(level);
        Matrix4f projection = new Matrix4f(RenderSystem.getProjectionMatrix());
        VertexSorting sorting = RenderSystem.getVertexSorting();

        // ---- 描画 --------------------------------------------------
        // Accelerated Rendering が入っている場合、ゴーストを描く間だけ通常の描き方にしてもらいます
        // (後でまとめて描かれると位置が抜け落ちてプレイヤーの真上に出るため。AcceleratedRenderingCompat を参照)
        boolean arVanilla = AcceleratedRenderingCompat.useVanillaPipeline();
        // SBW Optimized が本物の車両の分として控えている「描く予定」を、ゴーストを描く間だけ脇に避けます
        // (ゴーストの分だけを描き切るため。SbwOptimizedCompat.stashOthers を参照)
        Object sbwStash = SbwOptimizedCompat.stashOthers();
        try {
        for (GhostVehicle ghost : ghosts) {
            // 【デバッグ用】本物の横に並べるゴーストは本物と同じ段階で、それ以外はこれまでどおり天候の後に描きます
            boolean besideHere = debugBeside(ghost);
            if (entitiesStage != besideHere) continue;
            // SBW が既に消した弾は、ゴーストでも出しません
            if (removedBySbw(level, ghost, cam)) continue;
            // DH が Minecraft の画面を LOD へ置き換える距離か (本物の車両も見えなくなる距離)
            // DH の画面にゴーストを描く方式 (dhModel) のときだけ考えます。
            // ghostStyle = model のときにこれを考えると、本物とゴーストが同時に描かれて重なってしまいます
            boolean faded = dh && inDhFadeZone(ghost, cam);
            // 本物のエンティティが画面に描かれているならそちらに任せる (置き換えで見えなくなる距離は除く)
            // (【デバッグ用】並べて表示する機能が有効なら、本物が描かれていてもゴーストを描きます)
            if (!faded && !debugBeside(ghost) && realEntityDrawsItself(level, ghost, cam)) continue;
            // 読み込み済みの地形の中か (中なら、その場所の実際の明るさで描きます)
            boolean nearby = insideLoadedTerrain(level, ghost, cam);
            // 遠方 (または置き換えの距離) のゴーストは DH 側で描画済み
            if (dh && (!nearby || faded)) continue;

            Entity dummy = ghost.getDummy(level);
            if (dummy == null) continue;

            float t = ghost.lerpFactor(intervalMs);
            // 【デバッグ用】並べて表示するときは、本物の右横にずらします
            double gx = ghost.lerpX(t) + debugSideX(ghost, level, ghost.lerpYRot(t));
            double gy = ghost.lerpY(t);
            double gz = ghost.lerpZ(t) + debugSideZ(ghost, level, ghost.lerpYRot(t));
            float gyRot = ghost.lerpYRot(t);
            float gxRot = ghost.lerpXRot(t);
            float gRoll = ghost.lerpRoll(t);

            dummy.setPos(gx, gy, gz);
            dummy.setYRot(gyRot);
            dummy.setXRot(gxRot);
            dummy.setOldPosAndRot();
            dummy.setYRot(gyRot);
            dummy.setXRot(gxRot);

            // --- 車体のロール (アニメーション情報の有無に関係なく必ず反映) ---
            VehicleAnimationWriter.applyRoll(dummy, gRoll);

            // --- 可動部分 (砲塔・車輪・履帯・プロペラなど) を反映 ---
            GhostAnimation anim = ghost.lerpAnimation(t);
            if (anim != null && ghost.supportsAnimation(dummy)) {
                VehicleAnimationWriter.apply(dummy, anim);
                VehicleAnimationWriter.syncGear(dummy, ghost, anim);   // 脚の出し入れアニメーション
            }
            // 発射体は「発射直後で非表示」扱いにならないようにします
            if (ghost.projectile) VehicleAnimationWriter.prepareProjectile(dummy, ghost.vx, ghost.vy, ghost.vz);

            double rx = gx - cam.x;
            double ry = gy - cam.y;
            double rz = gz - cam.z;
            int light = lightFor(dispatcher, ghost, dummy, nearby);

            try {
                if (fullDetail && !ghost.projectile && legacyFullDetail()) {
                    // --- 【旧方式】通常モデルで描く (SBW の簡略モデルを使わせない) ---
                    // (SbwLodBypass が使えない古い SBW で、シェーダーを使っていないときだけ通ります)
                    // DhModelRenderer と同じ方法です。車両の位置を PoseStack ではなくモデルビュー行列の側に
                    // 入れると、画面上の位置は同じまま SBW からは距離 0 に見えるので、通常モデルが選ばれます。
                    buffers.endBatch();
                    modelViewStack.pushMatrix();
                    modelViewStack.translate((float) rx, (float) ry, (float) rz);
                    RenderSystem.applyModelViewMatrix();
                    // 半透明部分 (キャノピー等) の前後の並べ替えも、カメラの位置を基準にします
                    RenderSystem.setProjectionMatrix(projection,
                            VertexSorting.byDistance((float) -rx, (float) -ry, (float) -rz));
                    try {
                        dispatcher.render(dummy, 0.0D, 0.0D, 0.0D, gyRot, 1.0F, pose, buffers, light);
                        buffers.endBatch();
                        // SBW Optimized が後回しにした部品 (転輪・履帯など) を、ゴーストの位置のまま描き切らせます
                        SbwOptimizedCompat.flushQueuedModels();
                    } finally {
                        modelViewStack.popMatrix();
                        RenderSystem.applyModelViewMatrix();
                        RenderSystem.setProjectionMatrix(projection, sorting);
                    }
                } else {
                    // 位置は普通に PoseStack で渡します (シェーダーとの相性のため。SbwLodBypass を参照)。
                    // 通常モデルで描く設定なら、描く間だけ SBW の簡略モデルへの切り替えを止めます。
                    long lod = (fullDetail && !ghost.projectile) ? SbwLodBypass.begin() : SbwLodBypass.NOT_USED;
                    pose.pushPose();
                    pose.translate(rx, ry, rz);
                    try {
                        dispatcher.render(dummy, 0.0D, 0.0D, 0.0D, gyRot, 1.0F, pose, buffers, light);
                    } finally {
                        pose.popPose();
                        SbwLodBypass.end(lod);
                    }
                }
            } catch (Throwable e) {
                SuperbHorizons.LOGGER.warn("[Superb Horizons] ghost render failed for entity {}",
                        ghost.entityId, e);
                ghost.discardDummy();
            }
        }

        buffers.endBatch();
        // SBW Optimized が後回しにした部品 (転輪・履帯など) を、ゴーストの位置のまま描き切らせます
        SbwOptimizedCompat.flushQueuedModels();
        } finally {
            SbwOptimizedCompat.restoreOthers(sbwStash);
            AcceleratedRenderingCompat.restore(arVanilla);
        }

        // ---- 描画状態を元へ戻す ------------------------------------
        dispatcher.setRenderShadow(true);
        modelViewStack.popMatrix();
        RenderSystem.applyModelViewMatrix();

    }

    /**
     * SBW 本体が、この画面で自分の弾を既に消している (= ゴーストも出すべきでない) か。
     *
     * 描画距離の中では、SBW 本体の弾がこの画面に届いて表示されます。SBW は画面側で寿命などを見て
     * 弾を消すので、その範囲で本物の弾が見当たらないのは「SBW が消した」ということです。
     * その位置にゴーストを描くと、消えたはずの弾が残って見えてしまうので描きません。
     */
    public static boolean removedBySbw(ClientLevel level, GhostVehicle ghost, Vec3 cam) {
        if (!ghost.projectile) return false;
        Entity real = level.getEntity(ghost.entityId);
        if (real != null && !real.isRemoved()) return false;   // 本物がある (表示は isRealEntityShown で判断)
        double range = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0;
        double dx = ghost.x - cam.x, dz = ghost.z - cam.z;
        return dx * dx + dz * dz <= range * range;
    }

    /**
     * 本物の車両エンティティが、この画面で実際に描かれているか。
     *
     * 「エンティティが読み込まれている」だけでは不十分です。
     * Minecraft は、エンティティの大きさと「エンティティの描画距離」設定から
     * 描画する距離を決めていて、読み込まれていても遠ければ描きません。
     * そこでゴーストまで描かないと、車両が一時的に消えて見えてしまうため、
     * 実際に描かれる距離かどうかまで確認します。
     */
    public static boolean isRealEntityShown(ClientLevel level, GhostVehicle ghost, Vec3 cam) {
        Entity real = level.getEntity(ghost.entityId);
        if (real == null || real.isRemoved()) return false;
        try {
            return real.shouldRender(cam.x, cam.y, cam.z);
        } catch (Throwable e) {
            return true;   // 判定できない場合は、従来どおり本物に任せます
        }
    }

    /**
     * 本物の車両が「実際に」画面に描かれると信用して、ゴーストを描くのをやめてよいか。
     *
     * 描画距離の境目付近では、本物の車両が読み込まれていて Minecraft の判定も「描く」なのに、
     * 実際には描かれないことがあります (2026/10/15 のデバッグで確認: 境目の内側 1 チャンク分ほどで、
     * 本物に任せた戦車が当たり判定ごと見えなくなっていた)。
     * そこで、次のすべてを満たすときだけ本物に任せ、それ以外はゴーストを描きます。
     *  ・本物が読み込まれていて、Minecraft が描く距離の中にいる (isRealEntityShown)
     *  ・カメラからの横方向の距離が、描画距離より 1 チャンク内側まで
     *  ・その場所の地形 (セクション) を Minecraft が描画できる状態になっている
     * (本物も実際に描かれていた場合は、ゴーストと本物が同じ位置に重なるだけです)
     */
    public static boolean realEntityDrawsItself(ClientLevel level, GhostVehicle ghost, Vec3 cam) {
        // 本物が「実際に描かれたか」の記録 (Mixin) が使えるなら、それだけで判断します。
        // 事前の判定と違い、理由が何であれ本物が描かれていなければゴーストを描けます。
        if (RealRenderTracker.isActive()) return RealRenderTracker.renderedRecently(ghost.entityId);

        // --- 以下は予備 (記録の仕組みが動いていない場合の、従来の判定) ---
        if (!isRealEntityShown(level, ghost, cam)) return false;
        Entity real = level.getEntity(ghost.entityId);
        if (real == null) return false;
        double range = Math.max(0, Minecraft.getInstance().options.getEffectiveRenderDistance() - 1) * 16.0;
        double dx = real.getX() - cam.x, dz = real.getZ() - cam.z;
        if (dx * dx + dz * dz > range * range) return false;
        return sectionCompiled(real.blockPosition());
    }

    /** その場所の地形 (セクション) を Minecraft が描画できる状態か (本物の車両は、これが false だと描かれません)。 */
    public static boolean sectionCompiled(net.minecraft.core.BlockPos pos) {
        try {
            return Minecraft.getInstance().levelRenderer.isSectionCompiled(pos);
        } catch (Throwable e) {
            return true;
        }
    }

    /**
     * ゴーストを描く明るさ。
     *
     * worldLight = true (読み込み済みの地形の中) のときは、本物の車両と同じく
     * その場所の実際の明るさを使います (渓谷の底や木陰なら暗く、松明の近くなら明るく)。
     *
     * それ以外 (遠方の LOD 地形の範囲) では、その場所の明るさを調べると読み込まれていないチャンクの
     * 問い合わせで重くなるため、「屋外・空の光のみ」の固定値で描きます (夜は暗くなり、勝手に光りません)。
     * 曳光弾 (A-10 のガトリング・機銃の弾など) は、SBW が「自ら光る」設定にしているので、
     * 本物と同じくその明るさを使います。
     */
    public static int lightFor(EntityRenderDispatcher dispatcher, GhostVehicle ghost, Entity dummy, boolean worldLight) {
        try {
            if (worldLight) return dispatcher.getPackedLightCoords(dummy, 1.0F);   // 本物の車両と同じ問い合わせ
        } catch (Throwable e) {
            return GHOST_LIGHT;
        }
        if (!ghost.projectile) return GHOST_LIGHT;
        try {
            // Minecraft が本物のエンティティを描くときと同じ問い合わせです
            int block = LightTexture.block(dispatcher.getPackedLightCoords(dummy, 1.0F));
            return LightTexture.pack(block, 15);
        } catch (Throwable e) {
            return GHOST_LIGHT;
        }
    }

    /**
     * 描画用ダミーの経過 tick を進めます。
     * ダミーはワールドの tick 処理に乗らないため、ここで手動で進めないと
     * GeckoLib のアニメーション (砲の待機・射撃など) がゴーストだけ止まって見えます。
     */
    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.isPaused()) return;
        GhostVehicleStore.tickDummies();
        // 発射体のゴーストの弾道の煙
        GhostTrails.tick(GhostVehicleStore.all());
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        cleanup();
    }

    @SubscribeEvent
    public static void onLoggingIn(ClientPlayerNetworkEvent.LoggingIn event) {
        cleanup();
    }

    private static void cleanup() {
        GhostVehicleStore.clear();
        RealRenderTracker.clear();
        if (ModList.get().isLoaded("distanthorizons")) {
            DhModelRenderer.reset();
        }
    }
}
