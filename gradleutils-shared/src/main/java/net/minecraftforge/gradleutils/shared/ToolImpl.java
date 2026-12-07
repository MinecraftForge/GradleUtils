/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.gradleutils.shared;

import net.minecraftforge.util.download.DownloadUtils;
import net.minecraftforge.util.hash.HashStore;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.Directory;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.jetbrains.annotations.Nullable;

import javax.inject.Inject;
import java.io.File;
import java.io.IOException;
import java.io.Serial;
import java.nio.file.Files;
import java.util.Set;

record ToolImpl(
    String getName,
    ModuleVersionIdentifier getModule,
    String artifact,
    String fileName,
    String downloadUrl,
    int getJavaVersion,
    @Nullable String getMainClass,
    @Nullable String getMainModule,
    String mavenUrl
) implements ToolInternal {
    private static final @Serial long serialVersionUID = -862411638019629688L;

    private static final Logger LOGGER = Logging.getLogger(Tool.class);

    ToolImpl(String name, String artifact, String mavenUrl, int javaVersion, @Nullable String mainClass, @Nullable String mainModule) {
        this(name, SharedUtil.moduleOf(artifact), artifact, mavenUrl, javaVersion, mainClass, mainModule);
    }

    ToolImpl(String name, SharedUtil.SimpleModuleVersionIdentifier module, String artifact, String mavenUrl, int javaVersion, @Nullable String mainClass, @Nullable String mainModule) {
        this(
            name,
            module,
            artifact,
            module.getFileName(),
            module.getDownloadUrl(mavenUrl),
            javaVersion,
            mainClass,
            mainModule,
            mavenUrl
        );
    }

    private record Overrides(String downloadUrl, String fileName, String artifact){}

    private Overrides fillOverrides(Tool.Definition definition) {
        var downloadUrl = this.downloadUrl;
        var fileName = this.fileName;
        var artifact = this.artifact;

        if (definition.getArtifact().isPresent()) {
            artifact = definition.getArtifact().get();
            var parsed = SharedUtil.moduleOf(artifact);
            downloadUrl = parsed.getDownloadUrl(this.mavenUrl);
            fileName = parsed.getFileName();
        } else if (definition.getVersion().isPresent()) {
            var version = definition.getVersion().get();
            var parsed = SharedUtil.moduleOf(artifact).withVersion(version);
            artifact = parsed.toString();
            downloadUrl = parsed.getDownloadUrl(this.mavenUrl);
            fileName = parsed.getFileName();
        }
        return new Overrides(downloadUrl, fileName, artifact);
    }

    @Override
    public Tool.Resolved get(Provider<? extends Directory> cachesDir, ProviderFactory providers, ToolsExtensionImpl toolsExt) {
        var definition = toolsExt.definitions.maybeCreate(this.getName());

        FileCollection classpathFromGradle = toolsExt.getObjects().fileCollection();
        var classpathFromDownload = definition.getClasspath();
        var mainClass = definition.getMainClass().orElse(providers.provider(this::getMainClass)).getOrNull();
        var mainModule = definition.getMainModule().orElse(providers.provider(this::getMainModule)).getOrNull();
        var module = this.getModule();

        if (classpathFromDownload.isEmpty()) {
            var overrides = fillOverrides(definition);
            module = SharedUtil.moduleOf(overrides.artifact); // Update the module if needed

            classpathFromGradle = toolsExt.getProject().getConfigurations().detachedConfiguration(
                toolsExt.getDependencies().create(overrides.artifact)
            ).setTransitive(mainClass != null);
            classpathFromDownload = toolsExt.getObjects().fileCollection().from(
                providers.of(Source.class, spec -> spec.parameters(parameters -> {
                    parameters.getInputFile().set(cachesDir.map(d -> d.file("tools/" + overrides.fileName)));
                    parameters.getDownloadUrl().set(overrides.downloadUrl);
                }))
            );
        }

        return new ResolvedImpl(
            toolsExt.getObjects(),
            providers,
            this.getName(),
            module,
            classpathFromGradle,
            classpathFromDownload,
            mainClass,
            mainModule,
            definition.getJavaLauncher().orElse(providers.provider(() -> SharedUtil.launcherForStrictly(toolsExt.getJavaToolchains(), this.getJavaVersion()).get()))
        );
    }

    static abstract class DefinitionImpl implements Definition {
        private final String name;
        private final ConfigurableFileCollection classpath = this.getObjects().fileCollection();
        private final Property<String> mainClass = this.getObjects().property(String.class);
        private final Property<String> mainModule = this.getObjects().property(String.class);
        private final Property<JavaLauncher> javaLauncher = this.getObjects().property(JavaLauncher.class);
        private final Property<String> version = this.getObjects().property(String.class);
        private final Property<String> artifact = this.getObjects().property(String.class);

        protected abstract @Inject ObjectFactory getObjects();

        @Inject
        public DefinitionImpl(String name) {
            this.name = name;
        }

        @Override
        public String getName() {
            return this.name;
        }

        @Override
        public ConfigurableFileCollection getClasspath() {
            return this.classpath;
        }

        @Override
        public Property<String> getMainClass() {
            return this.mainClass;
        }

        @Override
        public Property<String> getMainModule() {
            return this.mainModule;
        }

        @Override
        public Property<JavaLauncher> getJavaLauncher() {
            return this.javaLauncher;
        }

        @Override
        public Property<String> getVersion() {
            return this.version;
        }

        @Override
        public Property<String> getArtifact() {
            return this.artifact;
        }
    }

    @SuppressWarnings("serial")
    static final class ResolvedImpl implements ToolInternal.Resolved {
        private final String name;
        private final ModuleVersionIdentifier module;
        private final FileCollection classpathFromGradle;
        private final FileCollection classpathFromDownload;
        private final @Nullable String mainClass;
        private final @Nullable String mainModule;
        private final Property<JavaLauncher> javaLauncher;

        // Lazy classpath: the gradle-vs-download decision is deferred until the
        // collection is actually resolved, by which point the project's
        // repositories (e.g. mavenLocal) are guaranteed to be wired up.
        private final FileCollection lazyClasspath;

        private ResolvedImpl(ObjectFactory objects, ProviderFactory providers, String name, ModuleVersionIdentifier module, FileCollection classpathFromGradle, FileCollection classpathFromDownload, @Nullable String mainClass, @Nullable String mainModule, Provider<? extends JavaLauncher> javaLauncher) {
            this.name = name;
            this.module = module;
            this.classpathFromGradle = classpathFromGradle;
            this.classpathFromDownload = classpathFromDownload;
            this.mainClass = mainClass;
            this.mainModule = mainModule;
            this.javaLauncher = objects.property(JavaLauncher.class).value(javaLauncher);
            this.lazyClasspath = objects.fileCollection().from(
                providers.provider(() -> {
                    try {
                        Set<File> files = classpathFromGradle.getFiles();
                        if (!files.isEmpty()) {
                            return files;
                        }
                    } catch (Exception e) {
                        LOGGER.info("Failed to resolve tool via gradle, falling back to download", e);
                    }
                    return classpathFromDownload.getFiles();
                })
            );
        }

        @Override
        public FileCollection getClasspath() {
            return this.lazyClasspath;
        }

        @Override
        public String getName() {
            return this.name;
        }

        @Override
        public ModuleVersionIdentifier getModule() {
            return this.module;
        }

        @Override
        public Property<JavaLauncher> getJavaLauncher() {
            return this.javaLauncher;
        }

        @Override
        public int getJavaVersion() {
            return this.javaLauncher.get().getMetadata().getLanguageVersion().asInt();
        }

        @Override
        public @Nullable String getMainClass() {
            return this.mainClass;
        }

        @Override
        public @Nullable String getMainModule() {
            return this.mainModule;
        }
    }

    static abstract class Source implements ValueSource<File, Source.Parameters> {
        interface Parameters extends ValueSourceParameters {
            RegularFileProperty getInputFile();

            Property<String> getDownloadUrl();
        }

        @Inject
        public Source() { }

        @Override
        public File obtain() {
            var parameters = this.getParameters();

            // inputs
            var downloadUrl = parameters.getDownloadUrl().get();

            // outputs
            var outFile = parameters.getInputFile().get().getAsFile();
            var name = outFile.getName();

            // in-house caching
            var cache = HashStore.fromFile(outFile).add("url", downloadUrl);

            if (outFile.exists() && cache.isSame()) {
                LOGGER.info("Default tool already downloaded: {}", name);
            } else {
                try {
                    LOGGER.info("Deleting out-of-date tool: {}", name);
                    Files.deleteIfExists(outFile.toPath());
                } catch (IOException e) {
                    throw new RuntimeException("Failed to delete out-of-date tool: " + name);
                }

                LOGGER.info("Downloading default tool: {}", name);
                try {
                    DownloadUtils.downloadFile(outFile, downloadUrl);
                } catch (IOException e) {
                    throw new RuntimeException("Failed to download default tool: " + name, e);
                }

                cache.save();
            }

            return outFile;
        }
    }
}
