package io.github.derechtepilz.bytecodeanalyser;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.ExceptionCatch;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.module.ModuleDescriptor;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Analysis implements Callable<AnalysisResult> {

    private final String moduleName;
    private final Path buildFolderPath;
    private final String allowedClassifier;

    private static final Pattern VERSION = Pattern.compile("\\d+\\.\\d+(\\.\\d+)?");
    private static final Pattern JAR_NAME = Pattern.compile(".*-\\d+(\\.\\d+)+(-SNAPSHOT)?(-(?<classifier>.+))?\\.jar");
    private static final String DEPENDENCY = "net/minecraft/";
    private static final Set<String> METHOD_MISSING = Set.of("<method does not exist>");

    public Analysis(String moduleName, Path modulePath, String allowedClassifier) {
        this.moduleName = moduleName;
        this.buildFolderPath = modulePath.resolve("build");
        this.allowedClassifier = allowedClassifier;
    }

    private void log(String message) {
        IO.println("[" + moduleName + "] " + message);
    }

    @Override
    public AnalysisResult call() throws Exception {
        List<AnalysisResult.IncompatibleMethod> incompatibleMethods = new ArrayList<>();
        for (List<Path> jars : findJars().values()) {
            jars.sort(Comparator.comparing(jar -> ModuleDescriptor.Version.parse(getVersion(jar))));
            Map<Path, Map<String, Set<String>>> methodsByJar = new LinkedHashMap<>();
            for (Path jar : jars) {
                methodsByJar.put(jar, readJar(jar));
            }
            incompatibleMethods.addAll(findIncompatibleMethods(methodsByJar));
        }
        return new AnalysisResult(List.copyOf(incompatibleMethods));
    }

    private String getVersion(Path jar) {
        return jar.getParent().getParent().getFileName().toString();
    }

    private Map<String, List<Path>> findJars() throws IOException {
        log("Looking for version folders in folder " + buildFolderPath);
        File[] files = buildFolderPath.toFile().listFiles(file -> file.isDirectory() && VERSION.matcher(file.getName()).matches());
        if (files == null) {
            throw new IOException("Found no versions to compare in module " + moduleName);
        }
        Map<String, List<Path>> jarsByClassifier = new TreeMap<>();
        Map<String, Set<String>> versionsByClassifier = new TreeMap<>();
        for (File versionFolder : files) {
            File[] jars = new File(versionFolder, "libs").listFiles((_, name) -> name.endsWith(".jar"));
            if (jars == null) {
                throw new IOException("Found no jar files for version " + versionFolder.getName());
            }
            for (File jar : jars) {
                String classifier = getClassifier(jar.getName());
                if (!allowedClassifier.equals(classifier)) {
                    continue;
                }
                jarsByClassifier.computeIfAbsent(classifier, _ -> new ArrayList<>()).add(jar.toPath());
                versionsByClassifier.computeIfAbsent(classifier, _ -> new TreeSet<>()).add(versionFolder.getName());
            }
        }
        if (jarsByClassifier.isEmpty()) {
            throw new IOException("Found no matching jars in " + buildFolderPath);
        }
        for (Map.Entry<String, Set<String>> entry : versionsByClassifier.entrySet()) {
            if (entry.getValue().size() != files.length) {
                throw new IOException("Classifier '" + entry.getKey() + "' only exists in " + entry.getValue());
            }
        }
        return jarsByClassifier;
    }

    private String getClassifier(String jarName) throws IOException {
        Matcher matcher = JAR_NAME.matcher(jarName);
        if (!matcher.matches()) {
            throw new IOException("Invalid jar name: " + jarName);
        }
        return Objects.requireNonNullElse(matcher.group("classifier"), "");
    }

    private Map<String, Set<String>> readJar(Path jar) throws IOException {
        Map<String, Set<String>> methods = new HashMap<>();
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            for (JarEntry entry : Collections.list(jarFile.entries())) {
                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                try (InputStream in = jarFile.getInputStream(entry)) {
                    readClass(ClassFile.of().parse(in.readAllBytes()), methods);
                }
            }
        }
        if (methods.isEmpty()) {
            throw new IOException("Found no methods in " + jar);
        }
        log(jar.getFileName() + ": " + methods.size() + " methods read");
        return methods;
    }

    private void readClass(ClassModel model, Map<String, Set<String>> methods) {
        String className = model.thisClass().asInternalName().replace('/', '.');
        for (MethodModel method : model.methods()) {
            String key = className + "." + method.methodName().stringValue() + method.methodTypeSymbol().displayDescriptor();
            Set<String> usages = methods.computeIfAbsent(key, _ -> new HashSet<>());
            addUsage(usages, method.methodType().stringValue());
            method.code().ifPresent(code -> {
                for (CodeElement element : code) {
                    readElement(element, usages);
                }
            });
        }
    }

    private void readElement(CodeElement element, Set<String> usages) {
        switch (element) {
            case InvokeInstruction i -> addUsage(usages, i.opcode() + " " + i.owner().asInternalName() + "." + i.name().stringValue() + i.type().stringValue());
            case FieldInstruction f -> addUsage(usages, f.opcode() + " " + f.owner().asInternalName() + "." + f.name().stringValue() + ":" + f.type().stringValue());
            case InvokeDynamicInstruction i -> {
                addUsage(usages, i.name().stringValue() + i.type().stringValue());
                for (ConstantDesc argument : i.bootstrapArgs()) {
                    switch (argument) {
                        case DirectMethodHandleDesc h -> addUsage(usages, h.kind() + " " + h.owner().descriptorString() + "." + h.methodName() + h.lookupDescriptor());
                        case MethodTypeDesc t -> addUsage(usages, t.descriptorString());
                        case ClassDesc c -> addUsage(usages, c.descriptorString());
                        default -> {}
                    }
                }
            }
            case NewObjectInstruction n -> addUsage(usages, n.className().asInternalName());
            case NewReferenceArrayInstruction n -> addUsage(usages, n.componentType().asInternalName());
            case NewMultiArrayInstruction n -> addUsage(usages, n.arrayType().asInternalName());
            case TypeCheckInstruction t -> addUsage(usages, t.type().asInternalName());
            case ExceptionCatch e -> e.catchType().ifPresent(type -> addUsage(usages, type.asInternalName()));
            case ConstantInstruction.LoadConstantInstruction l when l.constantEntry() instanceof ClassEntry c -> addUsage(usages, c.asInternalName());
            default -> {}
        }
    }

    private void addUsage(Set<String> usages, String usage) {
        if (usage.contains(DEPENDENCY)) {
            usages.add(usage);
        }
    }

    private List<AnalysisResult.IncompatibleMethod> findIncompatibleMethods(Map<Path, Map<String, Set<String>>> methodsByJar) {
        Set<String> allMethods = new TreeSet<>();
        methodsByJar.values().forEach(methods -> allMethods.addAll(methods.keySet()));

        List<AnalysisResult.IncompatibleMethod> incompatibleMethods = new ArrayList<>();
        for (String method : allMethods) {
            Map<Set<String>, Set<String>> versionsByUsage = new LinkedHashMap<>();
            methodsByJar.forEach((jar, methods) -> versionsByUsage.computeIfAbsent(methods.getOrDefault(method, METHOD_MISSING), _ -> new LinkedHashSet<>()).add(getVersion(jar)));
            if (versionsByUsage.size() == 1) {
                continue;
            }

            Set<String> commonUsages = new HashSet<>(versionsByUsage.keySet().iterator().next());
            versionsByUsage.keySet().forEach(commonUsages::retainAll);

            Map<String, List<String>> usagesByVersion = new LinkedHashMap<>();
            versionsByUsage.forEach((usages, versions) -> usagesByVersion.put(String.join(",", versions), usages.stream().filter(usage -> !commonUsages.contains(usage)).sorted().toList()));
            incompatibleMethods.add(new AnalysisResult.IncompatibleMethod(method, usagesByVersion));
        }
        return incompatibleMethods;
    }

}
