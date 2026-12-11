package wueffi.taskmanager.client.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(VulkanFeatureSets.class)
public abstract class VulkanExtensionsMixin {

    private static final FeatureSet TASKMANAGER$MEMORY_BUDGET = new FeatureSet(
        "TaskManager memory budget",
        Set.of("VK_EXT_memory_budget"),
        Set.of()
    );

    @Inject(method = "optionalFeatureSets", at = @At("RETURN"), cancellable = true)
    private static void taskmanager$addMemoryBudget(CallbackInfoReturnable<Set<FeatureSet>> cir) {
        Set<FeatureSet> sets = new ObjectOpenHashSet<>(cir.getReturnValue());
        sets.add(TASKMANAGER$MEMORY_BUDGET);
        cir.setReturnValue(sets);
    }
}
