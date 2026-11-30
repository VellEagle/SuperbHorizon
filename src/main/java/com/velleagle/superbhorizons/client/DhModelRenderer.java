package com.velleagle.superbhorizons.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.velleagle.superbhorizons.Config;
import com.velleagle.superbhorizons.SuperbHorizons;
import com.velleagle.superbhorizons.network.GhostAnimation;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import com.mojang.math.Axis;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;

import java.util.HashSet;
import java.util.Set;

/**
 * ゴーストモデルを、Distant Horizons 自身のフレームバッファへ描き込みます。
 *
 * ■ なぜこの方式なのか
 * DH は LOD 地形の深度を外から使える形で公開していません。
 * そのため、こちらの画面に描いたモデルを LOD 地形の裏に隠すことができませんでした。
 *
 * しかし DH が「描いた内容を画面へコピーする直前」に割り込めば、
 * その時点では DH のフレームバッファに LOD 地形の色と深度が入っています。
 * そこへモデルを描けば、前後関係は GPU の深度テストが自動的に処理します。
 * あとは DH が地形ごと画面へコピーしてくれます。
 *
 * 箱に置き換える方式と違い、モデルはそのままの形で残り、
 * 砲塔やプロペラなどのアニメーションもそのまま反映されます。
 *
 * ■ 座標変換について
 * DH は通常の描画とは別の遠近設定で描いているため、
 * DH 自身の「モデルビュー × 投影」行列を使う必要があります。
 * この行列にカメラからの相対座標を掛けると DH の画面座標になります
 * (深度判定の実装時に、バニラ側の計算と一致することを確認済みです)。
 *
 * そこで、この行列をまるごと投影行列として設定し、
 * モデルビュー側は車両の相対位置の平行移動だけにします。
 */
public class DhModelRenderer {

    private static boolean loggedFirst = false;
    private static boolean loggedNoMatrix = false;
    private static boolean loggedFailure = false;

    /** 直前のフレームで DH 側に描いた車両。通常の描画から除外するために使います。 */
    private static volatile Set<Integer> rendered = new HashSet<>();

    public static Set<Integer> renderedLastFrame() {
        return rendered;
    }

    /**
     * DH のコピー直前に呼ばれます。
     * ここで描いたものは DH の LOD 地形と正しく前後関係が付きます。
     */
    /** 先の組で判定した「DH の深度が逆向きか」(後の組で使い回します)。 */
    private static boolean earlyDepthReversed = false;
    private static boolean earlyDepthValid = false;

    /**
     * @param latePass false = 先の組 (他の DH 対応 Mod より先に呼ばれる。LOD 地形の範囲のゴーストを描く)
     *                 true  = 後の組 (Simple Clouds などより後に呼ばれる。描画距離の中のゴーストを描く)
     *                 理由は DhApplyShaderLateHook を参照してください。
     */
    public static void render(boolean latePass) {
        // 後の組が登録できていなければ、先の組がすべてのゴーストを描きます (従来どおり)
        boolean split = DhApplyShaderLateHook.isRegistered();
        if (!isEnabled()) {
            rendered = new HashSet<>();
            return;
        }

        float[] m = DhDepthHook.mvmProj;
        if (m == null || m.length < 16) {
            if (!loggedNoMatrix) {
                loggedNoMatrix = true;
                SuperbHorizons.LOGGER.warn(
                        "[Superb Horizons] DH の行列をまだ受け取れていません。"
                                + " 描画イベントの登録に失敗している可能性があります。");
            }
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) return;

        var ghosts = GhostVehicleStore.all();
        if (ghosts.isEmpty()) {
            rendered = new HashSet<>();
            return;
        }

        Camera camera = mc.gameRenderer.getMainCamera();
        Vec3 cam = camera.getPosition();

        Set<Integer> drawn = new HashSet<>();

        // --- この組で描くゴーストを先に選びます ---
        // 描くものが 1 台も無い組では、描画の準備 (深度の書き写し・OpenGL の状態の控えなど) を一切しません
        // (本物の車両が描かれているだけのときに、余計な処理で画面を乱さないため)
        java.util.List<GhostVehicle> todo = new java.util.ArrayList<>();
        for (GhostVehicle ghost : ghosts) {
            // DH が Minecraft の画面を LOD へ置き換える距離では、本物の車両が描かれていても見えなくなるため、
            // 下の 2 つの判定をせずに、ここ (DH の画面) へゴーストを描きます
            boolean faded = GhostRenderer.inDhFadeZone(ghost, cam);
            // 本物のエンティティが画面に描かれているならそちらに任せる
            // (読み込まれていても、遠くて描かれていない場合はゴーストを描きます)
            // (【デバッグ用】並べて表示する機能が有効なら、本物が描かれていてもゴーストを描きます)
            if (!faded && !GhostRenderer.debugBeside(ghost) && GhostRenderer.realEntityDrawsItself(level, ghost, cam)) {
                continue;
            }
            // 読み込み済みの地形の中にいるゴーストは、通常の描画 (GhostRenderer) で描きます
            boolean nearby = GhostRenderer.insideLoadedTerrain(level, ghost, cam);
            if (!faded && nearby) continue;
            // 描画距離の中のゴーストは後の組、LOD 地形の範囲のゴーストは先の組で描きます
            // (Simple Clouds の雲・霧がゴーストの形にくり抜かれないように。DhApplyShaderLateHook を参照)
            // 振り分けは距離だけで決めます (地形の準備状態は、地上に降りてから上昇した後などで変わるため)
            boolean inVanilla = GhostRenderer.insideVanillaRange(ghost, cam);
            if (split && inVanilla != latePass) continue;
            if (GhostRenderer.removedBySbw(level, ghost, cam)) continue;   // SBW が既に消した弾

            todo.add(ghost);
        }
        if (todo.isEmpty()) {
            if (!latePass) rendered = new HashSet<>();
            return;
        }


        // --- 描画状態を DH に合わせる ---
        Matrix4f previousProjection = RenderSystem.getProjectionMatrix();
        VertexSorting previousSorting = RenderSystem.getVertexSorting();
        PoseStack modelViewStack = RenderSystem.getModelViewStack();

        EntityRenderDispatcher dispatcher = mc.getEntityRenderDispatcher();
        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();

        // シェーダーパック使用時は、Oculus が LOD 地形を自前の遠近設定で描いています。
        // ゴーストも同じ設定で描かないと、LOD 地形と奥行きを比べられません。
        boolean shaderMode = ShaderDhOcclusion.isShaderPackInUse();
        Matrix4f dhMatrix = null;
        if (shaderMode) {
            dhMatrix = ShaderDhOcclusion.lodMatrix(DhDepthHook.nearClip, DhDepthHook.farClip);
        }
        if (dhMatrix == null) dhMatrix = toMatrix(m);

        // DH の深度が逆向き (手前ほど大きい) かどうか
        boolean depthReversed = false;
        try {
            if (latePass && earlyDepthValid) {
                // 後の組では、他の Mod が OpenGL の設定を書き換えた後なので、先の組の判定結果を使います
                depthReversed = earlyDepthReversed;
            } else {
                depthReversed = DhDepthDirection.isReversed(dhMatrix, camera, !shaderMode, !latePass);
            }
            if (!latePass) {
                earlyDepthReversed = depthReversed;
                earlyDepthValid = true;
            } else {
                earlyDepthValid = false;
            }
        } catch (Throwable ignored) {
            // 判定できない場合は通常の向きとして扱います
        }

        // ---- 位置と向きの渡し方 (シェーダーとの相性のため) ----
        // DH の行列 (dhMatrix) は「投影 × カメラの向き」が 1 つにまとまったものです。
        // 以前はこれをまるごと「投影行列」として渡していましたが、シェーダーパックは
        // 「モデルビュー行列 = カメラの向き」「投影行列 = 純粋な投影」という前提で、光・影・霧・TAA などを計算します。
        // そこで、カメラの向きと投影に分け直し、普通のエンティティと同じ形で渡します。
        Matrix4f viewRotation = new Matrix4f()
                .rotation(Axis.XP.rotationDegrees(camera.getXRot()))
                .rotate(Axis.YP.rotationDegrees(camera.getYRot() + 180.0F));
        // 視点の揺れ (歩くときの揺れ・ダメージの揺れ) を、本物の車両と同じくモデルビュー行列の側に入れます。
        // シェーダー (Oculus / Iris) 使用時は揺れがモデルビュー行列の側にあり、DH の行列にも入っています。
        // 投影の側に混ぜたままにすると、シェーダーが揺れを取りこぼし、歩くたびにゴーストが上下に動いて見えます。
        // (投影 = DH の行列 × (揺れ × カメラの向き)⁻¹。掛け合わせると DH の行列に戻るので、画面上の位置は同じです)
        Matrix4f viewBob = GhostRenderer.viewBob(camera, shaderMode);
        Matrix4f passProjection = new Matrix4f(dhMatrix).mul(new Matrix4f(viewBob).mul(viewRotation).invert());

        // 他の Mod (Simple Clouds など) と同じイベントの中で描くため、OpenGL の状態を控えておき、
        // 描き終わったら正確に戻します (GlStateGuard)。
        GlStateGuard glGuard = GlStateGuard.begin();
        // Accelerated Rendering が入っている場合、ゴーストを描く間だけ通常の描き方にしてもらいます
        // (後でまとめて描かれると位置が抜け落ちてプレイヤーの真上に出るため。AcceleratedRenderingCompat を参照)
        boolean arVanilla = AcceleratedRenderingCompat.useVanillaPipeline();
        // SBW Optimized が本物の車両の分として控えている「描く予定」を、ゴーストを描く間だけ脇に避けます
        // (ゴーストの分だけを描き切るため。SbwOptimizedCompat.stashOthers を参照)
        Object sbwStash = SbwOptimizedCompat.stashOthers();
        try {
            // DH の投影 (カメラの向きを除いたもの) を投影行列として設定します。
            RenderSystem.setProjectionMatrix(passProjection, VertexSorting.DISTANCE_TO_ORIGIN);

            modelViewStack.pushPose();
            modelViewStack.setIdentity();
            modelViewStack.mulPoseMatrix(viewBob);   // 視点の揺れ (上を参照)
            RenderSystem.applyModelViewMatrix();

            RenderSystem.enableDepthTest();
            RenderSystem.depthMask(true);
            RenderSystem.disableBlend();
            dispatcher.setRenderShadow(false);

            // シェーダー使用時: LOD 地形の奥行きを、ゴーストが書き込む深度バッファへ写します。
            // これで LOD 地形の裏にあるゴーストの部分は描かれなくなります。
            if (shaderMode) ShaderDhOcclusion.begin(depthReversed);

            // DH の深度が逆向きなら、深度の比較方向も逆にします。
            if (depthReversed) useReversedDepthTest();

            int intervalMs = Config.UPDATE_INTERVAL.get() * 50;
            boolean fullDetail = Config.GHOST_FULL_DETAIL.get();
            // 1.20.1 の Minecraft と同じく、カメラの向きは PoseStack 側に入れます
            // (車体の向き (法線) と光の向きの基準がそろい、明暗も正しくなります)
            PoseStack pose = new PoseStack();
            pose.mulPose(Axis.XP.rotationDegrees(camera.getXRot()));
            pose.mulPose(Axis.YP.rotationDegrees(camera.getYRot() + 180.0F));

            for (GhostVehicle ghost : todo) {
                Entity dummy = ghost.getDummy(level);
                if (dummy == null) continue;

                float t = ghost.lerpFactor(intervalMs);
                // 【デバッグ用】並べて表示するときは、本物の右横にずらします
                double gx = ghost.lerpX(t) + GhostRenderer.debugSideX(ghost, level, ghost.lerpYRot(t));
                double gy = ghost.lerpY(t);
                double gz = ghost.lerpZ(t) + GhostRenderer.debugSideZ(ghost, level, ghost.lerpYRot(t));
                float gyRot = ghost.lerpYRot(t);
                float gxRot = ghost.lerpXRot(t);
                float gRoll = ghost.lerpRoll(t);

                dummy.setPos(gx, gy, gz);
                dummy.setYRot(gyRot);
                dummy.setXRot(gxRot);
                dummy.setOldPosAndRot();
                dummy.setYRot(gyRot);
                dummy.setXRot(gxRot);

                // 車体のロール (アニメーション情報の有無に関係なく必ず反映)
                VehicleAnimationWriter.applyRoll(dummy, gRoll);

                // 可動部分 (砲塔・車輪・履帯・プロペラなど) と弾数を反映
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

                if (fullDetail && !ghost.projectile && GhostRenderer.legacyFullDetail()) {
                    // --- 【旧方式】通常モデルで描く (SBW の簡略モデルを使わせない) ---
                    // (SbwLodBypass が使えない古い SBW で、シェーダーを使っていないときだけ通ります)
                    // SBW は、描画時の位置 (PoseStack の平行移動) からカメラとの距離を測り、
                    // 遠ければ簡略モデル (LOD) に切り替えます。簡略モデルでは射撃アニメーションと
                    // 武装 (翼下のミサイル等) の表示が省略されます。
                    // そこで、車両の位置を PoseStack ではなく「モデルビュー行列」側に入れて描きます。
                    // 画面上の位置は全く同じですが、SBW からは距離 0 に見えるので通常モデルが選ばれます。
                    // モデルビュー行列は描画の瞬間に使われるため、1 台ずつ描き切ります。
                    if (depthReversed) useReversedDepthTest();
                    buffers.endBatch();
                    // カメラの向きで回した後の位置 (視点から見た位置) を、モデルビュー行列に入れます
                    Vector3f viewPos = pose.last().pose().transformPosition(
                            (float) rx, (float) ry, (float) rz, new Vector3f());
                    modelViewStack.pushPose();
                    modelViewStack.translate(viewPos.x(), viewPos.y(), viewPos.z());
                    RenderSystem.applyModelViewMatrix();
                    // 半透明部分 (キャノピー等) の前後の並べ替えも、カメラの位置を基準にします
                    RenderSystem.setProjectionMatrix(passProjection,
                            VertexSorting.byDistance(-viewPos.x(), -viewPos.y(), -viewPos.z()));
                    try {
                        if (depthReversed) useReversedDepthTest();
                        dispatcher.render(dummy, 0.0D, 0.0D, 0.0D, gyRot, 1.0F,
                                pose, buffers, GhostRenderer.lightFor(dispatcher, ghost, dummy, false));   // 車両は空の光のみ (夜は暗い)、曳光弾は自ら光る
                        if (depthReversed) useReversedDepthTest();
                        buffers.endBatch();
                        // SBW Optimized が後回しにした部品 (転輪・履帯など) を、ゴーストの位置のまま描き切らせます
                        if (depthReversed) useReversedDepthTest();
                        SbwOptimizedCompat.flushQueuedModels();
                        drawn.add(ghost.entityId);
                    } catch (Throwable e) {
                        ghost.discardDummy();
                    } finally {
                        modelViewStack.popPose();
                        RenderSystem.applyModelViewMatrix();
                        RenderSystem.setProjectionMatrix(passProjection, VertexSorting.DISTANCE_TO_ORIGIN);
                    }
                    continue;
                }

                // 位置は普通に PoseStack で渡します (シェーダーとの相性のため。SbwLodBypass を参照)。
                // 通常モデルで描く設定なら、描く間だけ SBW の簡略モデルへの切り替えを止めます。
                long lod = (fullDetail && !ghost.projectile) ? SbwLodBypass.begin() : SbwLodBypass.NOT_USED;
                pose.pushPose();
                pose.translate(rx, ry, rz);
                // 車両のレンダラーが途中で比較方法を変えていても、1 台ごとにかけ直します
                if (depthReversed) useReversedDepthTest();
                try {
                    dispatcher.render(dummy, 0.0D, 0.0D, 0.0D, gyRot, 1.0F,
                            pose, buffers, GhostRenderer.lightFor(dispatcher, ghost, dummy, false));   // 車両は空の光のみ (夜は暗い)、曳光弾は自ら光る
                    drawn.add(ghost.entityId);
                } catch (Throwable e) {
                    ghost.discardDummy();
                } finally {
                    SbwLodBypass.end(lod);
                }
                pose.popPose();
            }

            // 実際の描画はこの endBatch の中で行われるため、直前にもう一度かけ直します
            // (途中で別の比較方法に切り替えた描画があっても確実に効かせるため)。
            if (depthReversed) useReversedDepthTest();
            buffers.endBatch();
            // SBW Optimized が後回しにした部品 (転輪・履帯など) を、ゴーストの位置のまま描き切らせます
            if (depthReversed) useReversedDepthTest();
            SbwOptimizedCompat.flushQueuedModels();

            // シェーダー使用時: ゴーストが描かれなかった画素の深度を元に戻します
            ShaderDhOcclusion.end();

            if (!loggedFirst && !drawn.isEmpty()) {
                loggedFirst = true;
                SuperbHorizons.LOGGER.info(
                        "[Superb Horizons] DH のバッファへゴーストを描画しています ({}台)", drawn.size());
            }

        } catch (Throwable e) {
            if (!loggedFailure) {
                loggedFailure = true;
                SuperbHorizons.LOGGER.warn("[Superb Horizons] DH のバッファへの描画に失敗", e);
            }
        } finally {
            // 途中で失敗した場合も、深度バッファは必ず元に戻します (何もしていなければ何もしません)
            ShaderDhOcclusion.end();
            // 深度の比較方向を通常に戻します (Minecraft 側の記録と実際の状態を一致させる)
            if (depthReversed) {
                RenderSystem.depthFunc(GL11.GL_LEQUAL);
                GL11.glDepthFunc(GL11.GL_LEQUAL);
            }
            dispatcher.setRenderShadow(true);
            modelViewStack.popPose();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setProjectionMatrix(previousProjection, previousSorting);
            // SBW Optimized の「描く予定」(本物の車両の分) を元に戻します
            SbwOptimizedCompat.restoreOthers(sbwStash);
            // Accelerated Rendering の描き方を元に戻します
            AcceleratedRenderingCompat.restore(arVanilla);
            // OpenGL の状態を、ゴーストを描く前 (DH や他の Mod が使っていた状態) へ戻します
            glGuard.end();
        }

        if (latePass) {
            Set<Integer> merged = new HashSet<>(rendered);
            merged.addAll(drawn);
            rendered = merged;
        } else {
            rendered = drawn;
        }
    }

    /**
     * 深度の比較を「既存の値以上なら描く (GEQUAL)」に切り替えます。
     *
     * ■ 仕組み
     * Minecraft の描画設定 (RenderType) は、描画のたびに比較方法を
     * 「以下なら描く (LEQUAL)」に設定し直します。
     * ただし Minecraft は「今の設定」を記録していて、
     * 記録と同じ値を設定しようとした場合は OpenGL への命令を省略します。
     *
     * そこで、まず記録を LEQUAL にそろえてから、OpenGL にだけ直接 GEQUAL を設定します。
     * すると以降の「LEQUAL に設定」はすべて省略され、実際には GEQUAL のまま描かれます。
     * 終わったら finally で OpenGL を LEQUAL に戻し、記録と一致させます。
     * (モデルの描画方法が VBO などでも、同じ仕組みでまとめて効きます)
     */
    private static void useReversedDepthTest() {
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        GL11.glDepthFunc(GL11.GL_GEQUAL);
    }

    private static boolean isEnabled() {
        // 「ゴーストを描画しない」設定のときは DH 側にも描きません
        return Config.RENDER_GHOSTS.get() && GhostRenderer.useDhModel();
    }

    /**
     * DH から受け取った 16 個の数値を行列にします。
     *
     * DH の行列は行優先で並んでいます (深度判定の実装時に、
     * 自動判定で「行優先, ずれ=0.0000」と確認済みです)。
     * JOML の行列は列優先なので、並べ替えて渡す必要があります。
     * 間違えると転置された行列になり、モデルが妙な位置に出て、
     * 視点に応じて変形します。
     */
    private static Matrix4f toMatrix(float[] m) {
        // 行優先で届いた値を、列ごとに並べ替えます
        return new Matrix4f(
                m[0], m[4], m[8], m[12],
                m[1], m[5], m[9], m[13],
                m[2], m[6], m[10], m[14],
                m[3], m[7], m[11], m[15]);
    }

    public static void reset() {
        DhDepthDirection.reset();
        ShaderDhOcclusion.reset();
        loggedFirst = false;
        loggedFailure = false;
        loggedNoMatrix = false;
        rendered = new HashSet<>();
    }
}
