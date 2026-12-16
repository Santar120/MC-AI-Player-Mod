package com.example.aiplayer.client;

import com.example.aiplayer.NpcMob;
import java.util.Map;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.EntityType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A no-op entity renderer for the invisible NpcMob "brain" entity.
 *
 * The client's entity render dispatcher requires every entity in the world to have a renderer,
 * even invisible ones — it looks one up every frame while extracting visible entities and crashes
 * with a null renderer if none is registered. The NpcMob is never meant to be seen (the linked
 * Mannequin is the visible "face"), so this renderer simply reports that it should not render.
 */
public final class NpcMobRenderer extends EntityRenderer<NpcMob, EntityRenderState> {

    private static final Logger LOGGER = LoggerFactory.getLogger(NpcMobRenderer.class);
    private static boolean registered = false;

    /**
     * Subscribes to Forge's AddLayers event and registers the no-op NpcMob renderer into the
     * client's entity-renderer map. Forge 26.4 does not expose a public "register entity renderer"
     * event, so we reflectively read the (stable, non-obfuscated) renderers map from the event to
     * insert our renderer. Must be called once from the client mod constructor.
     */
    public static void init() {
        if (registered) {
            return;
        }
        registered = true;
        net.minecraftforge.client.event.EntityRenderersEvent.AddLayers.BUS.addListener(event -> {
            try {
                final java.lang.reflect.Field field =
                    net.minecraftforge.client.event.EntityRenderersEvent.AddLayers.class.getDeclaredField("renderers");
                field.setAccessible(true);
                @SuppressWarnings("unchecked")
                final Map<EntityType<?>, EntityRenderer<?, ?>> renderers =
                    (Map<EntityType<?>, EntityRenderer<?, ?>>) field.get(event);
                final EntityType<NpcMob> npcMobType = com.example.aiplayer.NpcManager.npcMobTypeOrNull();
                if (npcMobType != null) {
                    renderers.put(npcMobType, new NpcMobRenderer(event.getContext()));
                    LOGGER.info("Registered no-op NpcMob entity renderer");
                }
            } catch (final ReflectiveOperationException e) {
                LOGGER.error("Failed to register NpcMob entity renderer", e);
            }
        });
    }

    public NpcMobRenderer(final EntityRendererProvider.Context context) {
        super(context);
    }

    @Override
    public EntityRenderState createRenderState() {
        return new EntityRenderState();
    }

    @Override
    public boolean shouldRender(final NpcMob entity, final Frustum frustum,
                                final double x, final double y, final double z, final float delta) {
        // The NpcMob is invisible; never render it.
        return false;
    }
}