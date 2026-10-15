package com.spaceagle17.iris_shader_folder.functionality;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.spaceagle17.iris_shader_folder.IrisShaderFolder;
import com.spaceagle17.iris_shader_folder.config.ConfigManager;
import com.spaceagle17.iris_shader_folder.util.IrisLanguageAccess;
import com.spaceagle17.iris_shader_folder.util.ShaderPatternUtil;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipError;

public class ShaderTooltipSystem implements ConfigManager.ConfigUpdateListener {
    private static ShaderTooltipSystem INSTANCE;

    private static final String SHADER_DESCRIPTION_KEY = "shaderDescription";

    private final Map<String, String> tooltipCache = new HashMap<>();
    private final Map<String, String> descriptionCache = new HashMap<>();

    private List<TooltipRule> tooltipRules = new ArrayList<>();
    private List<String> lastTooltipPatterns = new ArrayList<>();

    private static final Gson GSON = new Gson();

    private long lastCacheRefreshTime = 0;
    private static final long CACHE_REFRESH_INTERVAL = 5000;
    private boolean rulesInitialized = false;

    private ShaderTooltipSystem() {
        ConfigManager.registerUpdateListener(this);
        updateRules();
    }

    public static ShaderTooltipSystem getInstance() {
        if (INSTANCE == null) {
            INSTANCE = new ShaderTooltipSystem();
        }
        return INSTANCE;
    }

    private static void debugLog(String message) {
        IrisShaderFolder.debugLog("[ShaderTooltipSystem]" + message);
    }

    public void updateRules() {
        List<String> tooltipPatterns = IrisShaderFolder.getInstance().getTooltipPatterns();
        boolean configChanged = !tooltipPatterns.equals(lastTooltipPatterns);

        if (!configChanged && rulesInitialized) {
            return;
        }

        lastTooltipPatterns = new ArrayList<>(tooltipPatterns);
        tooltipRules.clear();
        clearCache();

        for (String rule : tooltipPatterns) {
            rule = rule.trim();
            if (rule.isEmpty() || rule.startsWith("#")) continue;

            try {
                String[] parts = rule.split("\\s*\\[\\|\\]\\s*", 2);

                if (parts.length != 2) {
                    IrisShaderFolder.log(3, "Invalid tooltip rule format: " + rule);
                    continue;
                }

                String shaderPattern = parts[0].trim();
                String tooltipText = parts[1].trim();

                tooltipRules.add(new TooltipRule(shaderPattern, tooltipText));
                debugLog("Added tooltip rule for pattern: " + shaderPattern);
            } catch (Exception e) {
                IrisShaderFolder.log(3, "Error parsing tooltip rule: " + rule + ": " + e.getMessage());
            }
        }

        rulesInitialized = true;
    }

    public String getTooltip(String shaderName) {
        long currentTime = System.currentTimeMillis();
        if (currentTime - lastCacheRefreshTime > CACHE_REFRESH_INTERVAL) {
            clearCache();
            lastCacheRefreshTime = currentTime;
        }

        if (tooltipCache.containsKey(shaderName)) {
            return tooltipCache.get(shaderName);
        }

        String description = getDescription(shaderName);

        StringBuilder tooltipBuilder = new StringBuilder();

        if (description != null && !description.isEmpty()) {
            tooltipBuilder.append(description);
        }

        for (TooltipRule rule : tooltipRules) {
            if (ShaderPatternUtil.matchesPattern(shaderName, rule.getShaderPattern())) {
                if (tooltipBuilder.length() > 0) {
                    tooltipBuilder.append("\n");
                }
                tooltipBuilder.append(rule.getTooltipText());
            }
        }

        String tooltip = tooltipBuilder.toString();
        tooltipCache.put(shaderName, tooltip);
        return tooltip;
    }

    /**
     * Resolves the shader pack's description, searching Iris lang files first
     * (active locale down to en_us) and {@code shaders/pack.json} as a fallback.
     * Zipped packs are opened as a {@link FileSystem}, like Iris does, so both pack types share one code path.
     */
    private String getDescription(String shaderName) {
        if (descriptionCache.containsKey(shaderName)) {
            return descriptionCache.get(shaderName);
        }

        String description = null;

        try {
            List<String> codes = new ArrayList<>(IrisLanguageAccess.getActiveLanguageCodes());
            if (!codes.contains("en_us")) {
                codes.add("en_us");
            }

            Path packPath = IrisShaderFolder.shaderpacks.resolve(shaderName);
            if (Files.isDirectory(packPath)) {
                description = getDescriptionFromShadersDir(packPath.resolve("shaders"), codes, shaderName);
            } else if (shaderName.endsWith(".zip") && Files.exists(packPath)) {
                try (FileSystem zipSystem = FileSystems.newFileSystem(packPath, ShaderTooltipSystem.class.getClassLoader())) {
                    description = getDescriptionFromShadersDir(findZipShadersDir(zipSystem), codes, shaderName);
                }
            }
        } catch (Exception | ZipError e) {
            debugLog("Error getting description for: " + shaderName + ": " + e.getMessage());
        }

        descriptionCache.put(shaderName, description);
        return description;
    }

    /**
     * Mirrors Iris's {@code loadExternalZipShaderpack}
     * */
    private Path findZipShadersDir(FileSystem zipSystem) throws IOException {
        Path potentialShaderDir = zipSystem.getPath("shaders");
        if (Files.exists(potentialShaderDir)) {
            return potentialShaderDir;
        }

        Path root = zipSystem.getRootDirectories().iterator().next();
        try (Stream<Path> stream = Files.walk(root)) {
            return stream
                    .filter(Files::isDirectory)
                    .filter(path -> path.endsWith("shaders"))
                    .findFirst()
                    .orElse(potentialShaderDir);
        }
    }

    private String getDescriptionFromShadersDir(Path shadersDir, List<String> codes, String shaderName) {
        String description = getLangFileDescription(shadersDir.resolve("lang"), codes);
        if (description == null || description.isEmpty()) {
            debugLog("Shader description not found in lang files for shader: " + shaderName);
            description = getPackJsonDescription(shadersDir.resolve("pack.json"));
        }
        return description;
    }

    /**
     * Mirrors Iris's {@code LanguageMap}: lang file names are lowercased to get the language code,
     * so {@code en_US.lang}, {@code En_uS.lang} and {@code en_us.lang} all match {@code en_us}.
     * Yes this is annoying legacy jank...
     */
    private String getLangFileDescription(Path langDir, List<String> codes) {
        if (!Files.isDirectory(langDir)) return null;

        Map<String, Path> langFiles = new HashMap<>();
        try (Stream<Path> stream = Files.list(langDir)) {
            stream.filter(path -> !Files.isDirectory(path)).forEach(path -> {
                String fileName = path.getFileName().toString().toLowerCase(Locale.ROOT);
                if (fileName.endsWith(".lang")) {
                    langFiles.put(fileName.substring(0, fileName.lastIndexOf('.')), path);
                }
            });
        } catch (IOException e) {
            debugLog("Error listing lang folder: " + langDir + ": " + e.getMessage());
            return null;
        }

        for (String code : codes) {
            Path langPath = langFiles.get(code);
            if (langPath == null) continue;

            try (InputStreamReader reader = new InputStreamReader(Files.newInputStream(langPath), StandardCharsets.UTF_8)) {
                Properties properties = new Properties();
                properties.load(reader);
                String value = properties.getProperty(SHADER_DESCRIPTION_KEY);
                if (value != null && !value.isEmpty()) {
                    return value;
                }
            } catch (IOException e) {
                debugLog("Error reading lang file: " + langPath + ": " + e.getMessage());
            }
        }
        return null;
    }

    private String getPackJsonDescription(Path packJsonPath) {
        if (!Files.exists(packJsonPath)) return null;

        try {
            String content = new String(Files.readAllBytes(packJsonPath), StandardCharsets.UTF_8);
            return extractDescription(content);
        } catch (IOException e) {
            debugLog("Error reading pack.json: " + packJsonPath + ": " + e.getMessage());
            return null;
        }
    }

    private String extractDescription(String jsonContent) {
        try {
            JsonObject jsonObject = GSON.fromJson(jsonContent, JsonObject.class);
            if (jsonObject.has("shaderDescription")) {
                return jsonObject.get("shaderDescription").getAsString();
            }
            if (jsonObject.has("description")) {
                return jsonObject.get("description").getAsString();
            }
        } catch (JsonParseException e) {
            debugLog("Error parsing pack.json: " + e.getMessage());
        }
        return null;
    }

    public void clearCache() {
        tooltipCache.clear();
        descriptionCache.clear();
    }

    private static class TooltipRule {
        private final String shaderPattern;
        private final String tooltipText;

        public TooltipRule(String shaderPattern, String tooltipText) {
            this.shaderPattern = shaderPattern;
            this.tooltipText = tooltipText;
        }

        public String getShaderPattern() { return shaderPattern; }
        public String getTooltipText() { return tooltipText; }
    }

    @Override
    public void onConfigUpdate() {
        updateRules();
    }
}
