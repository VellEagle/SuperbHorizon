package com.velleagle.superbhorizons.client;

import net.minecraft.resources.ResourceLocation;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * SBW Optimized との連携。
 *
 * ■ なぜ必要か (2026/11/13 の報告: 「ゴーストの一部 (転輪・履帯) がプレイヤーの真上に常に表示される」)
 * SBW Optimized の旧方式の描画 (PolyMeshModel.queueInstance。Superb Modern Combat の転輪・履帯などで使用) は、
 * その場では描かずに「描く予定」として控えておき、後で (本物のエンティティを描き終えた時点で) まとめて描きます。
 * このとき控えるのは部品の行列だけで、描いた時点の「モデルビュー行列」は控えません。
 *
 * ゴーストは、車両の位置をモデルビュー行列の側に入れて描いているため (SBW の簡略モデルを使わせないため)、
 * 後でまとめて描かれると位置の情報が抜け落ち、カメラの位置 (= プレイヤーの真上) に描かれていました。
 * そこで、ゴーストを描いた直後に、その場で控えを描き切らせます。
 *
 * ■ 2026/11/29 追加 (「本物の車両の近くにいると、空に謎の黒い三角が出る」)
 * 「描き切らせる」処理は、ゴーストの分だけでなく、本物の車両などが控えていた分
 * (例: シェーダーの影の描画中に控えられた分) までまとめて描いてしまっていました。
 * それらはゴースト用の行列で描かれるので、画面上のおかしな位置に黒い三角として出ていました。
 * そこで、ゴーストを描く前に「他の分の控え」を脇に避けておき (stashOthers)、
 * ゴーストの分だけを描き切ったあとで元に戻します (restoreOthers)。
 *
 * SBW Optimized が入っていない環境では何もしません。
 */
final class SbwOptimizedCompat {

    private SbwOptimizedCompat() {}

    private static final String POLY_MESH_MODEL = "com.velleagle.sbwoptimized.meshloader.PolyMeshModel";

    private static boolean lookedUp = false;
    private static Method flushMethod;
    /** 控えがある部品モデルの一覧 (PolyMeshModel.modelsPendingFlush) */
    private static Field pendingSetField;
    /** 部品モデルごとの控え (PolyMeshModel.queuedInstances) */
    private static Field queuedListField;
    /** 部品モデルごとの控えのテクスチャ (PolyMeshModel.queuedTexture) */
    private static Field queuedTextureField;
    private static boolean stashWorks = false;

    private static void lookUp() {
        if (lookedUp) return;
        lookedUp = true;
        Class<?> c;
        try {
            c = Class.forName(POLY_MESH_MODEL, true, SbwOptimizedCompat.class.getClassLoader());
        } catch (Throwable ignored) {
            return;   // SBW Optimized が無い環境
        }
        try {
            flushMethod = c.getMethod("flushAllPendingModels");
        } catch (Throwable ignored) {
            flushMethod = null;   // 旧方式が無い版
        }
        try {
            pendingSetField = findField(c, "modelsPendingFlush", Collection.class, true);
            queuedListField = findField(c, "queuedInstances", List.class, false);
            queuedTextureField = findField(c, "queuedTexture", ResourceLocation.class, false);
            stashWorks = pendingSetField != null && queuedListField != null;
        } catch (Throwable ignored) {
            stashWorks = false;
        }
    }

    /** 名前で探し、見つからなければ型で探します (SBW Optimized の版が変わっても動くように) */
    private static Field findField(Class<?> c, String name, Class<?> type, boolean isStatic) {
        for (Field f : c.getDeclaredFields()) {
            if (f.getName().equals(name) && type.isAssignableFrom(f.getType())
                    && Modifier.isStatic(f.getModifiers()) == isStatic) {
                f.setAccessible(true);
                return f;
            }
        }
        Field found = null;
        for (Field f : c.getDeclaredFields()) {
            if (type.isAssignableFrom(f.getType()) && Modifier.isStatic(f.getModifiers()) == isStatic) {
                if (found != null) return null;   // 候補が複数あるときは決め打ちしません
                found = f;
            }
        }
        if (found != null) found.setAccessible(true);
        return found;
    }

    /** 「避ける処理はしたが、控えは 1 つも無かった」ことを表す印 */
    private static final Object NOTHING_PENDING = new Object();

    /** 脇に避けた控え (部品モデル 1 つ分) */
    private static final class Saved {
        final Object model;
        final List<Object> instances;
        final Object texture;

        Saved(Object model, List<Object> instances, Object texture) {
            this.model = model;
            this.instances = instances;
            this.texture = texture;
        }
    }

    /**
     * ゴーストを描く前に呼びます。今ある「他の分の控え」を脇に避けて、控えを空にします。
     * 戻り値は restoreOthers にそのまま渡してください (null のこともあります)。
     */
    @SuppressWarnings("unchecked")
    static Object stashOthers() {
        lookUp();
        if (!stashWorks) return null;
        try {
            Collection<Object> pending = (Collection<Object>) pendingSetField.get(null);
            if (pending == null) return null;
            if (pending.isEmpty()) return NOTHING_PENDING;
            List<Saved> saved = new ArrayList<>();
            for (Object model : new ArrayList<>(pending)) {
                List<Object> list = (List<Object>) queuedListField.get(model);
                List<Object> copy = list == null ? new ArrayList<>() : new ArrayList<>(list);
                Object texture = queuedTextureField != null ? queuedTextureField.get(model) : null;
                saved.add(new Saved(model, copy, texture));
                if (list != null) list.clear();
                if (queuedTextureField != null) queuedTextureField.set(model, null);
            }
            pending.clear();
            return saved;
        } catch (Throwable e) {
            stashWorks = false;   // うまくいかない版なら、以後は試しません
            return null;
        }
    }

    /**
     * ゴーストを描き終えたあとで呼びます。stashOthers で避けた控えを元に戻します。
     * (ゴーストの分が描き残されていた場合は、おかしな位置に描かれないよう捨てます)
     */
    @SuppressWarnings("unchecked")
    static void restoreOthers(Object stash) {
        // 避ける処理をしていなければ何もしません (他の分の控えを消してしまわないように)
        if (!stashWorks || stash == null) return;
        try {
            Collection<Object> pending = (Collection<Object>) pendingSetField.get(null);
            if (pending == null) return;
            // ゴーストの描き残し (通常は無い) を捨てます
            for (Object model : new ArrayList<>(pending)) {
                List<Object> list = (List<Object>) queuedListField.get(model);
                if (list != null) list.clear();
                if (queuedTextureField != null) queuedTextureField.set(model, null);
            }
            pending.clear();
            if (!(stash instanceof List)) return;
            for (Saved s : (List<Saved>) stash) {
                List<Object> list = (List<Object>) queuedListField.get(s.model);
                if (list != null) list.addAll(s.instances);
                if (queuedTextureField != null) queuedTextureField.set(s.model, s.texture);
                pending.add(s.model);
            }
        } catch (Throwable e) {
            stashWorks = false;
        }
    }

    /** SBW Optimized が控えている「描く予定」を、今の描画設定のまま描き切らせます。 */
    static void flushQueuedModels() {
        lookUp();
        if (flushMethod == null) return;
        try {
            flushMethod.invoke(null);
        } catch (Throwable ignored) {
            // 1 フレーム描き損ねても問題ないので黙って無視します
        }
    }
}
