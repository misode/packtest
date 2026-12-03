package io.github.misode.packtest;

import com.google.common.collect.*;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.commands.functions.CommandParser;
import net.minecraft.core.*;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.flag.FeatureFlagSet;
import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.NonNull;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

public class PackTestLibrary implements PreparableReloadListener {
    private static final FileToIdConverter LISTER = new FileToIdConverter("test", ".mcfunction");

    private final PackTestRegistries registries;
    private final CommandParser.Provider<CommandSourceStack> parserProvider;

    public PackTestLibrary(
            PermissionSet functionCompilationPermissions,
            HolderLookup.Provider registries,
            FeatureFlagSet enabledFeatures,
            ParseBox commandParseBox) {
        HolderLookup.Provider filteredRegistries = registries.filterFeatures(enabledFeatures);
        this.registries = new PackTestRegistries(filteredRegistries);
        this.parserProvider = id -> {
            final ValidationWrapper.Provider.Collecting collectingProvider = new ValidationWrapper.Provider.Collecting();
            final ParseContext compilationContext = new ParseContext.Simple(functionCompilationPermissions, filteredRegistries, enabledFeatures, collectingProvider);
            return new CommandParser<>() {
                @Override
                public @NonNull ContextChain<CommandSourceStack> parse(final @NonNull StringReader input) throws CommandSyntaxException {
                    return commandParseBox.parse(input, compilationContext).unpack();
                }

                @Override
                public void close() {
                    ProblemReporter.Collector problems = new ProblemReporter.Collector();
                    collectingProvider.validateAll(problems);
                    if (problems.hasAnyProblems()) {
                        PackTest.LOGGER.warn("Found validation issues in '{}': {}", id, problems.getTreeReport());
                        if (problems.hasErrors()) {
                            throw new IllegalStateException("Failed to validate function '" + id + "': " + problems.getReport());
                        }
                    }
                }
            };
        };
    }

    @Override
    public @NotNull CompletableFuture<Void> reload(
            @NotNull SharedState currentReload,
            @NotNull Executor taskExecutor,
            PreparationBarrier preparationBarrier,
            @NotNull Executor reloadExecutor) {
        ResourceManager manager = currentReload.resourceManager();
        CompletableFuture<RegistryAccess.Frozen> registryLoad = this.registries.load(manager, taskExecutor);

        CompletableFuture<Map<Identifier, CompletableFuture<PackTestFunction>>> testFunctions = CompletableFuture
                .supplyAsync(() -> LISTER.listMatchingResources(manager), taskExecutor)
                .thenComposeAsync(map -> prepareTestFunctions(map, taskExecutor));

        return CompletableFuture.allOf(registryLoad, testFunctions)
                .thenCompose(preparationBarrier::wait)
                .thenAcceptAsync((_) ->
                        this.registries.register(registryLoad.join(), collectTestFunctions(testFunctions.join())),
                        reloadExecutor);
    }

    private CompletableFuture<Map<Identifier, CompletableFuture<PackTestFunction>>> prepareTestFunctions(
            Map<Identifier, Resource> resources,
            Executor taskExecutor) {
        Map<Identifier, CompletableFuture<PackTestFunction>> result = new HashMap<>();
        for (Map.Entry<Identifier, Resource> entry : resources.entrySet()) {
            Identifier id = LISTER.fileToId(entry.getKey());
            result.put(id, CompletableFuture.supplyAsync(() -> {
                List<String> lines = readLines(entry.getValue());
                return PackTestFunction.fromLines(id, this.parserProvider, lines);
            }, taskExecutor));
        }

        return CompletableFuture.allOf(result.values().toArray(new CompletableFuture[0])).handle((_, _) -> result);
    }

    private static Map<Identifier, PackTestFunction> collectTestFunctions(Map<Identifier, CompletableFuture<PackTestFunction>> futures) {
        ImmutableMap.Builder<Identifier, PackTestFunction> result = ImmutableMap.builder();
        futures.forEach((id, future) -> future.handle((test, e) -> {
            if (e == null) {
                result.put(id, test);
            } else {
                PackTest.LOGGER.error("Failed to load test {}", id, e);
            }
            return null;
        }).join());
        return result.build();
    }

    private static List<String> readLines(Resource resource) {
        try (BufferedReader lvt1 = resource.openAsReader()) {
            return lvt1.lines().toList();
        } catch (IOException var6) {
            throw new CompletionException(var6);
        }
    }
}
