package dev.taliberti.jhier;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Analisador estático de bytecode Java (via ASM) que gera um relatório HTML
 * interativo (Diagrama UML em camadas + Matriz de Implementação/Override +
 * Grafo de Chamadas + Exportação Mermaid) para qualquer hierarquia de classes/interfaces.
 */
public class HierarchyInspector {

    public static void main(String[] args) throws Exception {
        CliOptions opts = CliOptions.parse(args);
        if (opts.help) {
            printUsage();
            return;
        }

        Path classesDir = resolveClassesDir(opts.classesDir);
        if (classesDir == null || !Files.isDirectory(classesDir)) {
            System.err.println("Erro: diretório de classes compiladas não encontrado.");
            System.err.println("Execute 'mvn test-compile' (ou 'mvn compile') primeiro, ou informe --classes <dir>.");
            System.exit(1);
        }

        Map<String, ClassInfo> allClasses = scanClasses(classesDir);
        if (allClasses.isEmpty()) {
            System.err.println("Nenhuma classe .class encontrada em: " + classesDir.toAbsolutePath());
            System.exit(1);
        }

        if (opts.listHierarchies || opts.root == null) {
            printHierarchies(allClasses, opts.pkgFilter);
            if (opts.root == null && !opts.listHierarchies) {
                System.out.println("\nDica: passe --root <NomeDaInterfaceOuClasse> para gerar o diagrama HTML.");
            }
            return;
        }

        ClassInfo rootClass = resolveRoot(allClasses, opts.root);
        if (rootClass == null) {
            System.exit(1);
        }

        String callPkgPrefix = opts.pkgFilter != null
                ? opts.pkgFilter.replace('.', '/')
                : inferPackagePrefix(rootClass.internalName);

        HierarchyModel model = buildHierarchyModel(allClasses, rootClass, callPkgPrefix);

        Path outFile = opts.outFile != null
                ? Paths.get(opts.outFile)
                : Paths.get("jhier-reports", "hierarchy-" + rootClass.simpleName + ".html");
        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }

        String json = toJson(model);
        String html = buildHtmlReport(model.rootSimpleName, json);
        Files.writeString(outFile, html, StandardCharsets.UTF_8);

        System.out.println("Hierarquia analisada a partir de: " + rootClass.fqn);
        System.out.println("  Tipos no grafo : " + model.nodes.size());
        System.out.println("  Relações UML   : " + model.edges.size());
        System.out.println("  Chamadas (call): " + model.calls.size());
        System.out.println("  Relatório HTML : " + outFile.toAbsolutePath());

        if (opts.openBrowser) {
            openInBrowser(outFile);
        }
    }

    private static void printUsage() {
        System.out.println("""
                jhier - Visualizador interativo de hierarquia Java, overrides e chamadas

                Uso:
                  jhier --list [--pkg com.empresa]
                  jhier --root <InterfaceOuClasse> [opções]

                Opções:
                  -r, --root <nome>     Interface ou classe raiz (nome simples ou FQN).
                  -l, --list            Lista interfaces/classes abstratas com subtipos no projeto.
                  -c, --classes <dir>   Diretório de .class (padrão: target/classes ou build/classes/java/main).
                  -p, --pkg <prefixo>   Prefixo de pacote para filtrar chamadas internas (padrão: inferido da raiz).
                  -o, --out <arquivo>   Caminho do HTML de saída (padrão: jhier-reports/hierarchy-<Nome>.html).
                      --open            Abre o HTML gerado automaticamente no navegador.
                  -h, --help            Exibe esta ajuda.
                """);
    }

    private static Path resolveClassesDir(String explicit) {
        if (explicit != null) {
            return Paths.get(explicit);
        }
        List<String> candidates = List.of(
                "target/classes",
                "build/classes/java/main",
                "out/production"
        );
        for (String c : candidates) {
            Path p = Paths.get(c);
            if (Files.isDirectory(p)) {
                return p;
            }
        }
        return null;
    }

    private static void openInBrowser(Path file) {
        String os = System.getProperty("os.name", "").toLowerCase();
        try {
            if (os.contains("mac")) {
                new ProcessBuilder("open", file.toAbsolutePath().toString()).start();
            } else if (os.contains("linux")) {
                new ProcessBuilder("xdg-open", file.toAbsolutePath().toString()).start();
            } else if (os.contains("win")) {
                new ProcessBuilder("cmd", "/c", "start", "", file.toAbsolutePath().toString()).start();
            }
        } catch (IOException e) {
            System.err.println("Aviso: não foi possível abrir o navegador automaticamente: " + e.getMessage());
        }
    }

    // ==================== CLI ====================

    static final class CliOptions {
        String root;
        String classesDir;
        String pkgFilter;
        String outFile;
        boolean listHierarchies;
        boolean openBrowser;
        boolean help;

        static CliOptions parse(String[] args) {
            CliOptions o = new CliOptions();
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "-h", "--help" -> o.help = true;
                    case "-l", "--list" -> o.listHierarchies = true;
                    case "--open" -> o.openBrowser = true;
                    case "-r", "--root" -> o.root = nextArg(args, ++i, a);
                    case "-c", "--classes" -> o.classesDir = nextArg(args, ++i, a);
                    case "-p", "--pkg" -> o.pkgFilter = nextArg(args, ++i, a);
                    case "-o", "--out" -> o.outFile = nextArg(args, ++i, a);
                    default -> {
                        if (!a.startsWith("-") && o.root == null) {
                            o.root = a;
                        } else {
                            System.err.println("Argumento desconhecido: " + a);
                            o.help = true;
                        }
                    }
                }
            }
            return o;
        }

        private static String nextArg(String[] args, int idx, String flag) {
            if (idx >= args.length) {
                throw new IllegalArgumentException("Faltou valor para " + flag);
            }
            return args[idx];
        }
    }

    // ==================== BYTECODE SCANNING ====================

    static Map<String, ClassInfo> scanClasses(Path classesDir) throws IOException {
        Map<String, ClassInfo> map = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(classesDir)) {
            List<Path> classFiles = walk
                    .filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".class"))
                    .sorted()
                    .toList();

            for (Path cf : classFiles) {
                try (InputStream in = Files.newInputStream(cf)) {
                    ClassReader reader = new ClassReader(in);
                    ClassScannerVisitor visitor = new ClassScannerVisitor();
                    reader.accept(visitor, ClassReader.SKIP_FRAMES);
                    ClassInfo info = visitor.build();
                    if (info != null && !info.isSynthetic && !info.isAnonymous) {
                        map.put(info.internalName, info);
                    }
                }
            }
        }
        return map;
    }

    static final class ClassScannerVisitor extends ClassVisitor {
        String internalName;
        String superName;
        List<String> interfaces = new ArrayList<>();
        int access;
        boolean isSynthetic;
        boolean isAnonymous;

        final List<RawMethod> methods = new ArrayList<>();
        final Map<String, List<RawCall>> lambdaCalls = new HashMap<>();
        final Map<String, List<String>> lambdaLinks = new HashMap<>();
        final Map<String, String> bridgeToTargetKey = new HashMap<>();

        ClassScannerVisitor() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            this.internalName = name;
            this.superName = superName;
            this.access = access;
            this.isSynthetic = (access & Opcodes.ACC_SYNTHETIC) != 0;
            this.isAnonymous = isAnonymousClassName(name);
            if (interfaces != null) {
                this.interfaces.addAll(List.of(interfaces));
            }
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            if ("<clinit>".equals(name)) {
                return null;
            }
            boolean isSyntheticMethod = (access & Opcodes.ACC_SYNTHETIC) != 0;
            boolean isBridge = (access & Opcodes.ACC_BRIDGE) != 0;
            String methodId = name + descriptor;

            if (isBridge) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String targetName, String targetDesc, boolean isInterface) {
                        if (owner.equals(internalName) && targetName.equals(name)) {
                            String bridgeKey = paramKey(name, descriptor);
                            String targetKey = paramKey(targetName, targetDesc);
                            bridgeToTargetKey.put(targetKey, bridgeKey);
                        }
                    }
                };
            }

            if (isSyntheticMethod && name.startsWith("lambda$")) {
                List<RawCall> calls = new ArrayList<>();
                lambdaCalls.put(methodId, calls);
                return new MethodBodyCollector(internalName, methodId, calls, lambdaLinks);
            }

            if (isSyntheticMethod) {
                return null;
            }

            RawMethod rm = new RawMethod();
            rm.name = name;
            rm.descriptor = descriptor;
            rm.paramKey = paramKey(name, descriptor);
            rm.signatureDisplay = formatSignature(name, descriptor);
            rm.visibility = visibilityOf(access);
            rm.isAbstract = (access & Opcodes.ACC_ABSTRACT) != 0;
            rm.isStatic = (access & Opcodes.ACC_STATIC) != 0;
            rm.isFinal = (access & Opcodes.ACC_FINAL) != 0;
            rm.isConstructor = "<init>".equals(name);
            methods.add(rm);

            return new MethodBodyCollector(internalName, methodId, rm.calls, lambdaLinks);
        }

        ClassInfo build() {
            if (internalName == null) return null;

            // Inline calls made inside lambdas back into the declaring method
            for (RawMethod rm : methods) {
                String methodId = rm.name + rm.descriptor;
                Set<String> visited = new HashSet<>();
                Deque<String> queue = new ArrayDeque<>(lambdaLinks.getOrDefault(methodId, List.of()));
                while (!queue.isEmpty()) {
                    String lam = queue.poll();
                    if (!visited.add(lam)) continue;
                    rm.calls.addAll(lambdaCalls.getOrDefault(lam, List.of()));
                    queue.addAll(lambdaLinks.getOrDefault(lam, List.of()));
                }
                // Record bridge alias (for generic interface implementations)
                rm.bridgeParamKey = bridgeToTargetKey.get(rm.paramKey);
            }

            ClassInfo ci = new ClassInfo();
            ci.internalName = internalName;
            ci.fqn = internalName.replace('/', '.');
            ci.simpleName = simpleNameOf(internalName);
            ci.packageName = packageOf(internalName);
            ci.superName = superName;
            ci.interfaces = List.copyOf(interfaces);
            ci.isSynthetic = isSynthetic;
            ci.isAnonymous = isAnonymous;
            ci.kind = kindOf(access, superName);
            ci.methods = methods;
            return ci;
        }
    }

    static final class MethodBodyCollector extends MethodVisitor {
        private final String currentClass;
        private final String currentMethodId;
        private final List<RawCall> calls;
        private final Map<String, List<String>> lambdaLinks;

        MethodBodyCollector(String currentClass, String currentMethodId,
                            List<RawCall> calls, Map<String, List<String>> lambdaLinks) {
            super(Opcodes.ASM9);
            this.currentClass = currentClass;
            this.currentMethodId = currentMethodId;
            this.calls = calls;
            this.lambdaLinks = lambdaLinks;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            if ("<clinit>".equals(name)) return;
            calls.add(new RawCall(owner, name, descriptor, paramKey(name, descriptor)));
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bsm, Object... bsmArgs) {
            if (bsm != null && "java/lang/invoke/LambdaMetafactory".equals(bsm.getOwner())) {
                for (Object arg : bsmArgs) {
                    if (arg instanceof Handle h) {
                        if (h.getOwner().equals(currentClass) && h.getName().startsWith("lambda$")) {
                            lambdaLinks.computeIfAbsent(currentMethodId, k -> new ArrayList<>())
                                    .add(h.getName() + h.getDesc());
                        } else if (!h.getName().startsWith("lambda$")) {
                            calls.add(new RawCall(h.getOwner(), h.getName(), h.getDesc(), paramKey(h.getName(), h.getDesc())));
                        }
                    }
                }
            }
        }
    }

    // ==================== LIST / RESOLVE ====================

    private static void printHierarchies(Map<String, ClassInfo> allClasses, String pkgFilter) {
        String pkgPrefix = pkgFilter != null ? pkgFilter.replace('.', '/') : null;
        Map<String, Set<String>> directChildren = buildChildrenIndex(allClasses);

        record Entry(ClassInfo ci, int totalSubtypes, int directSubtypes) {}
        List<Entry> entries = new ArrayList<>();

        for (ClassInfo ci : allClasses.values()) {
            if (pkgPrefix != null && !ci.internalName.startsWith(pkgPrefix)) continue;
            if (!"INTERFACE".equals(ci.kind) && !"ABSTRACT_CLASS".equals(ci.kind)) {
                if (directChildren.getOrDefault(ci.internalName, Set.of()).isEmpty()) continue;
            }
            Set<String> descendants = collectDescendants(ci.internalName, directChildren);
            if (!descendants.isEmpty()) {
                entries.add(new Entry(ci, descendants.size(), directChildren.getOrDefault(ci.internalName, Set.of()).size()));
            }
        }

        entries.sort(Comparator.comparingInt(Entry::totalSubtypes).reversed()
                .thenComparing(e -> e.ci.fqn));

        System.out.println("Hierarquias encontradas (" + entries.size() + "):\n");
        System.out.printf("%-14s %-6s %-6s %s%n", "TIPO", "TOTAL", "DIR.", "CLASSE / INTERFACE");
        System.out.println("-".repeat(90));
        int limit = Math.min(entries.size(), 50);
        for (int i = 0; i < limit; i++) {
            Entry e = entries.get(i);
            System.out.printf("%-14s %-6d %-6d %s%n",
                    e.ci.kind, e.totalSubtypes, e.directSubtypes, e.ci.fqn);
        }
        if (entries.size() > limit) {
            System.out.println("... e mais " + (entries.size() - limit) + " (use --pkg para filtrar).");
        }
    }

    private static ClassInfo resolveRoot(Map<String, ClassInfo> allClasses, String rootQuery) {
        String normalizedInternal = rootQuery.replace('.', '/');
        if (allClasses.containsKey(normalizedInternal)) {
            return allClasses.get(normalizedInternal);
        }

        List<ClassInfo> exactSimple = allClasses.values().stream()
                .filter(c -> c.simpleName.equals(rootQuery) || c.simpleName.endsWith("." + rootQuery))
                .toList();
        if (exactSimple.size() == 1) {
            return exactSimple.get(0);
        }
        if (exactSimple.size() > 1) {
            System.err.println("Nome ambíguo '" + rootQuery + "'. Escolha o nome completo (FQN):");
            exactSimple.forEach(c -> System.err.println("  - " + c.fqn));
            return null;
        }

        List<ClassInfo> partial = allClasses.values().stream()
                .filter(c -> c.simpleName.toLowerCase().contains(rootQuery.toLowerCase())
                        || c.fqn.toLowerCase().contains(rootQuery.toLowerCase()))
                .sorted(Comparator.comparing(c -> c.fqn))
                .limit(15)
                .toList();
        System.err.println("Classe ou interface não encontrada: " + rootQuery);
        if (!partial.isEmpty()) {
            System.err.println("Você quis dizer uma destas?");
            partial.forEach(c -> System.err.println("  - " + c.fqn));
        }
        return null;
    }

    private static Map<String, Set<String>> buildChildrenIndex(Map<String, ClassInfo> allClasses) {
        Map<String, Set<String>> children = new HashMap<>();
        for (ClassInfo ci : allClasses.values()) {
            if (ci.superName != null && allClasses.containsKey(ci.superName)) {
                children.computeIfAbsent(ci.superName, k -> new LinkedHashSet<>()).add(ci.internalName);
            }
            for (String iface : ci.interfaces) {
                if (allClasses.containsKey(iface)) {
                    children.computeIfAbsent(iface, k -> new LinkedHashSet<>()).add(ci.internalName);
                }
            }
        }
        return children;
    }

    private static Set<String> collectDescendants(String rootInternal, Map<String, Set<String>> childrenIndex) {
        Set<String> result = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>(childrenIndex.getOrDefault(rootInternal, Set.of()));
        while (!queue.isEmpty()) {
            String curr = queue.poll();
            if (result.add(curr)) {
                queue.addAll(childrenIndex.getOrDefault(curr, Set.of()));
            }
        }
        return result;
    }

    // ==================== HIERARCHY MODEL & ORIGIN ANALYSIS ====================

    private static HierarchyModel buildHierarchyModel(
            Map<String, ClassInfo> allClasses,
            ClassInfo root,
            String callPkgPrefix
    ) {
        Map<String, Set<String>> childrenIndex = buildChildrenIndex(allClasses);

        // 1. Collect root + all descendants
        Set<String> selected = new LinkedHashSet<>();
        selected.add(root.internalName);
        selected.addAll(collectDescendants(root.internalName, childrenIndex));

        // 2. Also include project-internal ancestors of every selected node
        //    (e.g. if a concrete class extends AbstractBase or implements a second project interface)
        Deque<String> ancestorQueue = new ArrayDeque<>(selected);
        while (!ancestorQueue.isEmpty()) {
            String curr = ancestorQueue.poll();
            ClassInfo ci = allClasses.get(curr);
            if (ci == null) continue;
            if (ci.superName != null && allClasses.containsKey(ci.superName) && selected.add(ci.superName)) {
                ancestorQueue.add(ci.superName);
            }
            for (String iface : ci.interfaces) {
                if (allClasses.containsKey(iface) && selected.add(iface)) {
                    ancestorQueue.add(iface);
                }
            }
        }

        // 3. Build UML edges within selected set
        List<UmlEdge> edges = new ArrayList<>();
        for (String name : selected) {
            ClassInfo ci = allClasses.get(name);
            if (ci.superName != null && selected.contains(ci.superName)) {
                edges.add(new UmlEdge(ci.internalName, ci.superName, "EXTENDS"));
            }
            for (String iface : ci.interfaces) {
                if (selected.contains(iface)) {
                    String rel = "INTERFACE".equals(ci.kind) ? "EXTENDS" : "IMPLEMENTS";
                    edges.add(new UmlEdge(ci.internalName, iface, rel));
                }
            }
        }

        // 4. Compute topological layer (depth from top-most ancestors)
        Map<String, Integer> layers = computeLayers(selected, allClasses);

        // 4b. Build global incoming callers index across ALL non-test classes in the project
        Map<String, List<MethodCallDto>> incomingByTarget = buildIncomingCallersIndex(allClasses, selected);

        // 5. Analyze methods, origins, overrides, inherited methods, and calls
        List<NodeDto> nodes = new ArrayList<>();
        List<CallEdgeDto> callEdges = new ArrayList<>();
        Map<String, MatrixRowBuilder> matrixRows = new LinkedHashMap<>();

        // Order classes: layer asc, kind order (INTERFACE -> ABSTRACT -> CONCRETE), simpleName asc
        List<String> orderedNames = selected.stream()
                .sorted(Comparator
                        .comparingInt((String n) -> layers.getOrDefault(n, 0))
                        .thenComparingInt(n -> kindOrder(allClasses.get(n).kind))
                        .thenComparing(n -> allClasses.get(n).simpleName))
                .toList();

        // Pre-index non-constructor methods per class by paramKey (and bridgeParamKey)
        Map<String, Map<String, RawMethod>> classMethodsByKey = new HashMap<>();
        for (String name : orderedNames) {
            ClassInfo ci = allClasses.get(name);
            Map<String, RawMethod> byKey = new LinkedHashMap<>();
            for (RawMethod m : ci.methods) {
                if (m.isConstructor) continue;
                byKey.put(m.paramKey, m);
                if (m.bridgeParamKey != null) {
                    byKey.putIfAbsent(m.bridgeParamKey, m);
                }
            }
            classMethodsByKey.put(name, byKey);
        }

        for (String name : orderedNames) {
            ClassInfo ci = allClasses.get(name);
            boolean isRoot = ci.internalName.equals(root.internalName);

            List<String> superClassChain = collectSuperClassChain(ci, allClasses);
            List<String> ancestorInterfaces = collectAncestorInterfacesBfs(ci, allClasses);

            List<MethodDto> methodDtos = new ArrayList<>();
            Set<String> declaredKeys = new HashSet<>();

            for (RawMethod m : ci.methods) {
                if (m.isConstructor) continue;
                declaredKeys.add(m.paramKey);
                if (m.bridgeParamKey != null) declaredKeys.add(m.bridgeParamKey);

                MethodClassification cls = classifyDeclaredMethod(
                        ci, m, root, superClassChain, ancestorInterfaces, allClasses, classMethodsByKey
                );

                // Collect incoming callers (who calls THIS method across the project, excluding tests)
                List<MethodCallDto> incomingCallers = new ArrayList<>();
                Set<String> dedupIncoming = new HashSet<>();
                for (MethodCallDto inc : incomingByTarget.getOrDefault(ci.internalName + "#" + m.paramKey, List.of())) {
                    if (dedupIncoming.add(inc.targetInternal + "#" + inc.targetSig)) {
                        incomingCallers.add(inc);
                    }
                }
                if (m.bridgeParamKey != null) {
                    for (MethodCallDto inc : incomingByTarget.getOrDefault(ci.internalName + "#" + m.bridgeParamKey, List.of())) {
                        if (dedupIncoming.add(inc.targetInternal + "#" + inc.targetSig)) {
                            incomingCallers.add(inc);
                        }
                    }
                }

                // Collect inter-class calls within the hierarchy for the optional Call Graph arrows
                for (RawCall rc : m.calls) {
                    if ("<init>".equals(rc.ownerMethod)) continue;
                    String resolvedOwner = rc.owner;
                    if (rc.owner.equals(ci.internalName)
                            && !classMethodsByKey.getOrDefault(ci.internalName, Map.of()).containsKey(rc.paramKey)) {
                        String provider = findMethodProvider(rc.paramKey, superClassChain, ancestorInterfaces, classMethodsByKey);
                        if (provider != null) {
                            resolvedOwner = provider;
                        }
                    }
                    if (selected.contains(resolvedOwner) && !resolvedOwner.equals(ci.internalName)) {
                        callEdges.add(new CallEdgeDto(
                                ci.internalName,
                                resolvedOwner,
                                m.name,
                                rc.ownerMethod,
                                m.signatureDisplay,
                                formatSignature(rc.ownerMethod, rc.descriptor)
                        ));
                    }
                }

                methodDtos.add(new MethodDto(
                        m.name,
                        m.paramKey,
                        m.signatureDisplay,
                        m.visibility,
                        m.isAbstract,
                        m.isStatic,
                        "INTERFACE".equals(ci.kind) && !m.isAbstract && !m.isStatic,
                        cls.originKind,
                        cls.originTypeSimple,
                        cls.originTypeInternal,
                        cls.allDefiningInterfaces,
                        incomingCallers
                ));

                // Register in matrix if method belongs to any interface/superclass in hierarchy OR is declared on an interface/abstract class
                if (!m.isStatic && (!"OWN".equals(cls.originKind) || "INTERFACE".equals(ci.kind) || "ABSTRACT_CLASS".equals(ci.kind))) {
                    String canonicalKey = m.bridgeParamKey != null ? m.bridgeParamKey : m.paramKey;
                    String defOwner = cls.contractOwnerInternal != null ? cls.contractOwnerInternal : ci.internalName;
                    String defOwnerSimple = allClasses.containsKey(defOwner)
                            ? allClasses.get(defOwner).simpleName
                            : simpleNameOf(defOwner);
                    String rowId = defOwner + "#" + canonicalKey;
                    MatrixRowBuilder row = matrixRows.computeIfAbsent(rowId, k ->
                            new MatrixRowBuilder(rowId, defOwner, defOwnerSimple, m.name, m.signatureDisplay, canonicalKey));
                    String cellStatus;
                    if ("INTERFACE".equals(ci.kind)) {
                        cellStatus = m.isAbstract ? "DECLARES" : "DEFAULT";
                    } else if (m.isAbstract) {
                        cellStatus = "DECLARES";
                    } else if ("OVERRIDES_CLASS".equals(cls.originKind) || "OVERRIDES_DEFAULT".equals(cls.originKind)) {
                        cellStatus = "OVERRIDE";
                    } else {
                        cellStatus = "IMPLEMENTS";
                    }
                    row.cells.put(ci.internalName, new MatrixCell(cellStatus, cls.originTypeSimple, incomingCallers.size()));
                }
            }

            // Inherited concrete methods (not overridden by ci)
            List<MethodDto> inheritedDtos = new ArrayList<>();
            if (!"INTERFACE".equals(ci.kind)) {
                Set<String> seenInherited = new HashSet<>(declaredKeys);
                for (String sup : superClassChain) {
                    ClassInfo supInfo = allClasses.get(sup);
                    if (supInfo == null) continue;
                    for (RawMethod sm : supInfo.methods) {
                        if (sm.isConstructor || sm.isStatic || sm.isAbstract || "private".equals(sm.visibility)) continue;
                        if (seenInherited.add(sm.paramKey)) {
                            inheritedDtos.add(new MethodDto(
                                    sm.name, sm.paramKey, sm.signatureDisplay, sm.visibility,
                                    false, false, false,
                                    "INHERITED", supInfo.simpleName, supInfo.internalName,
                                    List.of(), List.of()
                            ));
                            // Update matrix cell as INHERITED if row exists
                            updateInheritedMatrixCell(matrixRows, sm, ci.internalName, supInfo.simpleName);
                        }
                    }
                }
                for (String iface : ancestorInterfaces) {
                    ClassInfo ifaceInfo = allClasses.get(iface);
                    if (ifaceInfo == null) continue;
                    for (RawMethod im : ifaceInfo.methods) {
                        if (im.isConstructor || im.isStatic || im.isAbstract) continue;
                        if (seenInherited.add(im.paramKey)) {
                            inheritedDtos.add(new MethodDto(
                                    im.name, im.paramKey, im.signatureDisplay, im.visibility,
                                    false, false, true,
                                    "INHERITED_DEFAULT", ifaceInfo.simpleName, ifaceInfo.internalName,
                                    List.of(ifaceInfo.simpleName), List.of()
                            ));
                            updateInheritedMatrixCell(matrixRows, im, ci.internalName, ifaceInfo.simpleName);
                        }
                    }
                }
            }

            List<MethodDto> allNodeMethods = new ArrayList<>(methodDtos);
            allNodeMethods.addAll(inheritedDtos);

            nodes.add(new NodeDto(
                    ci.internalName,
                    ci.fqn,
                    ci.simpleName,
                    ci.packageName,
                    ci.kind,
                    isRoot,
                    layers.getOrDefault(ci.internalName, 0),
                    ci.superName != null && selected.contains(ci.superName) ? ci.superName : null,
                    ci.interfaces.stream().filter(selected::contains).toList(),
                    allNodeMethods
            ));
        }

        // Deduplicate class-level call edges (aggregate by from->to->method)
        List<CallEdgeDto> uniqueCallEdges = callEdges.stream()
                .distinct()
                .toList();

        // Sort matrix rows by owner layer, owner name, method name
        List<MatrixRowDto> matrixRowDtos = matrixRows.values().stream()
                .sorted(Comparator
                        .comparingInt((MatrixRowBuilder r) -> layers.getOrDefault(r.ownerInternal, 0))
                        .thenComparing(r -> r.ownerSimple)
                        .thenComparing(r -> r.methodName))
                .map(MatrixRowBuilder::build)
                .toList();

        return new HierarchyModel(
                root.internalName,
                root.fqn,
                root.simpleName,
                callPkgPrefix != null ? callPkgPrefix.replace('/', '.') : "",
                nodes,
                edges,
                uniqueCallEdges,
                matrixRowDtos
        );
    }

    private static void updateInheritedMatrixCell(
            Map<String, MatrixRowBuilder> matrixRows,
            RawMethod inheritedMethod,
            String classInternal,
            String fromSimple
    ) {
        String key = inheritedMethod.bridgeParamKey != null ? inheritedMethod.bridgeParamKey : inheritedMethod.paramKey;
        for (MatrixRowBuilder row : matrixRows.values()) {
            if (row.paramKey.equals(key) && !row.cells.containsKey(classInternal)) {
                row.cells.put(classInternal, new MatrixCell("INHERITED", fromSimple, 0));
            }
        }
    }

    private static MethodClassification classifyDeclaredMethod(
            ClassInfo ci,
            RawMethod m,
            ClassInfo root,
            List<String> superClassChain,
            List<String> ancestorInterfaces,
            Map<String, ClassInfo> allClasses,
            Map<String, Map<String, RawMethod>> classMethodsByKey
    ) {
        if (m.isStatic || "private".equals(m.visibility)) {
            return new MethodClassification("OWN", null, null, null, List.of());
        }

        String lookupKey = m.bridgeParamKey != null ? m.bridgeParamKey : m.paramKey;

        // 1. Check superclass chain for concrete override or abstract implementation
        String concreteSuper = null;
        String abstractSuper = null;
        for (String sup : superClassChain) {
            RawMethod sm = classMethodsByKey.getOrDefault(sup, Map.of()).get(lookupKey);
            if (sm != null && !sm.isStatic && !"private".equals(sm.visibility)) {
                if (!sm.isAbstract && concreteSuper == null) {
                    concreteSuper = sup;
                } else if (sm.isAbstract && abstractSuper == null) {
                    abstractSuper = sup;
                }
            }
        }

        // 2. Check all ancestor interfaces (ordered from top-most / root first)
        List<String> definingInterfaces = new ArrayList<>();
        String defaultIface = null;
        for (String iface : ancestorInterfaces) {
            RawMethod im = classMethodsByKey.getOrDefault(iface, Map.of()).get(lookupKey);
            if (im != null && !im.isStatic) {
                definingInterfaces.add(iface);
                if (!im.isAbstract && defaultIface == null) {
                    defaultIface = iface;
                }
            }
        }

        // Find the top-most contract owner (prefer root if root defines it, else highest ancestor interface, else abstract super)
        String contractOwner = null;
        if (definingInterfaces.contains(root.internalName)) {
            contractOwner = root.internalName;
        } else if (!definingInterfaces.isEmpty()) {
            // Pick the highest interface (the last in BFS is farthest/highest ancestor)
            contractOwner = definingInterfaces.get(definingInterfaces.size() - 1);
        } else if (abstractSuper != null) {
            contractOwner = abstractSuper;
        } else if (concreteSuper != null) {
            contractOwner = concreteSuper;
        }

        List<String> definingSimpleNames = definingInterfaces.stream()
                .map(n -> allClasses.containsKey(n) ? allClasses.get(n).simpleName : simpleNameOf(n))
                .distinct()
                .toList();

        if (concreteSuper != null) {
            return new MethodClassification(
                    "OVERRIDES_CLASS",
                    allClasses.get(concreteSuper).simpleName,
                    concreteSuper,
                    contractOwner,
                    definingSimpleNames
            );
        }
        if (defaultIface != null && !"INTERFACE".equals(ci.kind)) {
            return new MethodClassification(
                    "OVERRIDES_DEFAULT",
                    allClasses.get(defaultIface).simpleName,
                    defaultIface,
                    contractOwner,
                    definingSimpleNames
            );
        }
        if (definingInterfaces.contains(root.internalName)) {
            return new MethodClassification(
                    "IMPLEMENTS_ROOT",
                    root.simpleName,
                    root.internalName,
                    root.internalName,
                    definingSimpleNames
            );
        }
        if (!definingInterfaces.isEmpty()) {
            String nearest = definingInterfaces.get(0);
            return new MethodClassification(
                    "IMPLEMENTS_INTERFACE",
                    allClasses.get(nearest).simpleName,
                    nearest,
                    contractOwner,
                    definingSimpleNames
            );
        }
        if (abstractSuper != null) {
            return new MethodClassification(
                    "IMPLEMENTS_ABSTRACT",
                    allClasses.get(abstractSuper).simpleName,
                    abstractSuper,
                    abstractSuper,
                    definingSimpleNames
            );
        }
        return new MethodClassification("OWN", null, null, null, List.of());
    }

    private static Map<String, List<MethodCallDto>> buildIncomingCallersIndex(
            Map<String, ClassInfo> allClasses,
            Set<String> selected
    ) {
        Map<String, Set<String>> declaredKeysByClass = new HashMap<>();
        for (ClassInfo ci : allClasses.values()) {
            Set<String> keys = new HashSet<>();
            for (RawMethod m : ci.methods) {
                if (m.isConstructor) continue;
                keys.add(m.paramKey);
                if (m.bridgeParamKey != null) keys.add(m.bridgeParamKey);
            }
            declaredKeysByClass.put(ci.internalName, keys);
        }

        Map<String, List<MethodCallDto>> index = new HashMap<>();
        for (ClassInfo caller : allClasses.values()) {
            if (isTestClass(caller)) continue;
            List<String> callerSupers = null;
            List<String> callerIfaces = null;

            for (RawMethod cm : caller.methods) {
                for (RawCall rc : cm.calls) {
                    if ("<init>".equals(rc.ownerMethod)) continue;

                    String targetOwner = rc.owner;
                    if (allClasses.containsKey(targetOwner)
                            && !declaredKeysByClass.getOrDefault(targetOwner, Set.of()).contains(rc.paramKey)) {
                        ClassInfo targetInfo = allClasses.get(targetOwner);
                        List<String> tSupers = targetOwner.equals(caller.internalName)
                                ? (callerSupers != null ? callerSupers : (callerSupers = collectSuperClassChain(caller, allClasses)))
                                : collectSuperClassChain(targetInfo, allClasses);
                        List<String> tIfaces = targetOwner.equals(caller.internalName)
                                ? (callerIfaces != null ? callerIfaces : (callerIfaces = collectAncestorInterfacesBfs(caller, allClasses)))
                                : collectAncestorInterfacesBfs(targetInfo, allClasses);
                        String resolved = findProviderByKeys(rc.paramKey, tSupers, tIfaces, declaredKeysByClass);
                        if (resolved != null) {
                            targetOwner = resolved;
                        }
                    }

                    if (!selected.contains(targetOwner)) continue;
                    if (targetOwner.equals(caller.internalName) && rc.paramKey.equals(cm.paramKey)) continue;

                    String key = targetOwner + "#" + rc.paramKey;
                    index.computeIfAbsent(key, k -> new ArrayList<>()).add(new MethodCallDto(
                            caller.internalName,
                            caller.simpleName,
                            cm.name,
                            cm.signatureDisplay,
                            selected.contains(caller.internalName)
                    ));
                }
            }
        }
        return index;
    }

    private static String findProviderByKeys(
            String paramKey,
            List<String> superClassChain,
            List<String> ancestorInterfaces,
            Map<String, Set<String>> declaredKeysByClass
    ) {
        for (String sup : superClassChain) {
            if (declaredKeysByClass.getOrDefault(sup, Set.of()).contains(paramKey)) {
                return sup;
            }
        }
        for (String iface : ancestorInterfaces) {
            if (declaredKeysByClass.getOrDefault(iface, Set.of()).contains(paramKey)) {
                return iface;
            }
        }
        return null;
    }

    private static boolean isTestClass(ClassInfo ci) {
        String s = ci.simpleName;
        return s.endsWith("Test") || s.endsWith("Tests") || s.endsWith("IT")
                || s.endsWith("IntegrationTest") || ci.packageName.contains(".test.");
    }

    private static String findMethodProvider(
            String paramKey,
            List<String> superClassChain,
            List<String> ancestorInterfaces,
            Map<String, Map<String, RawMethod>> classMethodsByKey
    ) {
        for (String sup : superClassChain) {
            if (classMethodsByKey.getOrDefault(sup, Map.of()).containsKey(paramKey)) {
                return sup;
            }
        }
        for (String iface : ancestorInterfaces) {
            if (classMethodsByKey.getOrDefault(iface, Map.of()).containsKey(paramKey)) {
                return iface;
            }
        }
        return null;
    }

    private static List<String> collectSuperClassChain(ClassInfo ci, Map<String, ClassInfo> allClasses) {
        List<String> chain = new ArrayList<>();
        String curr = ci.superName;
        while (curr != null && allClasses.containsKey(curr) && !chain.contains(curr)) {
            chain.add(curr);
            curr = allClasses.get(curr).superName;
        }
        return chain;
    }

    private static List<String> collectAncestorInterfacesBfs(ClassInfo ci, Map<String, ClassInfo> allClasses) {
        List<String> result = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();

        for (String iface : ci.interfaces) {
            if (allClasses.containsKey(iface) && visited.add(iface)) {
                queue.add(iface);
            }
        }
        // Also interfaces implemented by superclasses
        for (String sup : collectSuperClassChain(ci, allClasses)) {
            ClassInfo supInfo = allClasses.get(sup);
            for (String iface : supInfo.interfaces) {
                if (allClasses.containsKey(iface) && visited.add(iface)) {
                    queue.add(iface);
                }
            }
        }

        while (!queue.isEmpty()) {
            String curr = queue.poll();
            result.add(curr);
            ClassInfo ifaceInfo = allClasses.get(curr);
            if (ifaceInfo != null) {
                for (String parentIface : ifaceInfo.interfaces) {
                    if (allClasses.containsKey(parentIface) && visited.add(parentIface)) {
                        queue.add(parentIface);
                    }
                }
            }
        }
        return result;
    }

    private static Map<String, Integer> computeLayers(Set<String> selected, Map<String, ClassInfo> allClasses) {
        Map<String, Integer> memo = new HashMap<>();
        for (String name : selected) {
            depthOf(name, selected, allClasses, memo, new HashSet<>());
        }
        return memo;
    }

    private static int depthOf(String name, Set<String> selected, Map<String, ClassInfo> allClasses,
                               Map<String, Integer> memo, Set<String> visiting) {
        if (memo.containsKey(name)) return memo.get(name);
        if (!visiting.add(name)) return 0;

        ClassInfo ci = allClasses.get(name);
        int maxParent = -1;
        if (ci.superName != null && selected.contains(ci.superName)) {
            maxParent = Math.max(maxParent, depthOf(ci.superName, selected, allClasses, memo, visiting));
        }
        for (String iface : ci.interfaces) {
            if (selected.contains(iface)) {
                maxParent = Math.max(maxParent, depthOf(iface, selected, allClasses, memo, visiting));
            }
        }
        int depth = maxParent + 1;
        memo.put(name, depth);
        visiting.remove(name);
        return depth;
    }

    // ==================== HELPERS ====================

    private static boolean isAnonymousClassName(String internalName) {
        int dollar = internalName.lastIndexOf('$');
        if (dollar < 0 || dollar == internalName.length() - 1) return false;
        String suffix = internalName.substring(dollar + 1);
        return suffix.chars().allMatch(Character::isDigit);
    }

    private static String simpleNameOf(String internalName) {
        int slash = internalName.lastIndexOf('/');
        String s = slash >= 0 ? internalName.substring(slash + 1) : internalName;
        return s.replace('$', '.');
    }

    private static String packageOf(String internalName) {
        int slash = internalName.lastIndexOf('/');
        return slash >= 0 ? internalName.substring(0, slash).replace('/', '.') : "";
    }

    private static String inferPackagePrefix(String internalName) {
        String[] parts = internalName.split("/");
        if (parts.length >= 3) {
            return parts[0] + "/" + parts[1] + "/" + parts[2];
        }
        if (parts.length == 2) {
            return parts[0];
        }
        return null;
    }

    private static String kindOf(int access, String superName) {
        if ((access & Opcodes.ACC_INTERFACE) != 0) return "INTERFACE";
        if ((access & Opcodes.ACC_ENUM) != 0) return "ENUM";
        if ("java/lang/Record".equals(superName)) return "RECORD";
        if ((access & Opcodes.ACC_ABSTRACT) != 0) return "ABSTRACT_CLASS";
        return "CONCRETE_CLASS";
    }

    private static int kindOrder(String kind) {
        return switch (kind) {
            case "INTERFACE" -> 0;
            case "ABSTRACT_CLASS" -> 1;
            default -> 2;
        };
    }

    private static String visibilityOf(int access) {
        if ((access & Opcodes.ACC_PUBLIC) != 0) return "public";
        if ((access & Opcodes.ACC_PROTECTED) != 0) return "protected";
        if ((access & Opcodes.ACC_PRIVATE) != 0) return "private";
        return "package";
    }

    private static String paramKey(String name, String descriptor) {
        int endParen = descriptor.indexOf(')');
        return name + (endParen >= 0 ? descriptor.substring(0, endParen + 1) : descriptor);
    }

    private static String formatSignature(String name, String descriptor) {
        Type[] args = Type.getArgumentTypes(descriptor);
        Type ret = Type.getReturnType(descriptor);
        String argStr = Stream.of(args)
                .map(HierarchyInspector::shortTypeName)
                .collect(Collectors.joining(", "));
        return shortTypeName(ret) + " " + name + "(" + argStr + ")";
    }

    private static String shortTypeName(Type t) {
        String className = t.getClassName();
        int dot = className.lastIndexOf('.');
        String simple = dot >= 0 ? className.substring(dot + 1) : className;
        return simple.replace('$', '.');
    }

    // ==================== DATA CLASSES ====================

    static final class ClassInfo {
        String internalName;
        String fqn;
        String simpleName;
        String packageName;
        String superName;
        List<String> interfaces;
        String kind;
        boolean isSynthetic;
        boolean isAnonymous;
        List<RawMethod> methods;
    }

    static final class RawMethod {
        String name;
        String descriptor;
        String paramKey;
        String bridgeParamKey;
        String signatureDisplay;
        String visibility;
        boolean isAbstract;
        boolean isStatic;
        boolean isFinal;
        boolean isConstructor;
        List<RawCall> calls = new ArrayList<>();
    }

    record RawCall(String owner, String ownerMethod, String descriptor, String paramKey) {}

    record MethodClassification(
            String originKind,
            String originTypeSimple,
            String originTypeInternal,
            String contractOwnerInternal,
            List<String> allDefiningInterfaces
    ) {}

    record UmlEdge(String from, String to, String kind) {}

    record CallEdgeDto(String from, String to, String fromMethod, String toMethod, String fromSig, String toSig) {}

    record MethodCallDto(String targetInternal, String targetSimple, String targetMethod, String targetSig, boolean inHierarchy) {}

    record MethodDto(
            String name,
            String paramKey,
            String signature,
            String visibility,
            boolean isAbstract,
            boolean isStatic,
            boolean isDefault,
            String originKind,
            String originTypeSimple,
            String originTypeInternal,
            List<String> definingInterfaces,
            List<MethodCallDto> calls
    ) {}

    record NodeDto(
            String id,
            String fqn,
            String simpleName,
            String packageName,
            String kind,
            boolean isRoot,
            int layer,
            String superClass,
            List<String> interfaces,
            List<MethodDto> methods
    ) {}

    record MatrixCell(String status, String fromSimple, int outgoingCalls) {}

    static final class MatrixRowBuilder {
        final String id;
        final String ownerInternal;
        final String ownerSimple;
        final String methodName;
        final String signature;
        final String paramKey;
        final Map<String, MatrixCell> cells = new LinkedHashMap<>();

        MatrixRowBuilder(String id, String ownerInternal, String ownerSimple, String methodName, String signature, String paramKey) {
            this.id = id;
            this.ownerInternal = ownerInternal;
            this.ownerSimple = ownerSimple;
            this.methodName = methodName;
            this.signature = signature;
            this.paramKey = paramKey;
        }

        MatrixRowDto build() {
            return new MatrixRowDto(id, ownerInternal, ownerSimple, methodName, signature, paramKey, cells);
        }
    }

    record MatrixRowDto(
            String id,
            String ownerInternal,
            String ownerSimple,
            String methodName,
            String signature,
            String paramKey,
            Map<String, MatrixCell> cells
    ) {}

    record HierarchyModel(
            String rootId,
            String rootFqn,
            String rootSimpleName,
            String callPackagePrefix,
            List<NodeDto> nodes,
            List<UmlEdge> edges,
            List<CallEdgeDto> calls,
            List<MatrixRowDto> matrixRows
    ) {}

    // ==================== JSON SERIALIZER (ZERO EXTRA DEPS) ====================

    private static String toJson(HierarchyModel m) {
        StringBuilder sb = new StringBuilder(16384);
        sb.append("{");
        field(sb, "rootId", m.rootId).append(",");
        field(sb, "rootFqn", m.rootFqn).append(",");
        field(sb, "rootSimpleName", m.rootSimpleName).append(",");
        field(sb, "callPackagePrefix", m.callPackagePrefix).append(",");

        sb.append("\"nodes\":[");
        for (int i = 0; i < m.nodes.size(); i++) {
            if (i > 0) sb.append(",");
            NodeDto n = m.nodes.get(i);
            sb.append("{");
            field(sb, "id", n.id).append(",");
            field(sb, "fqn", n.fqn).append(",");
            field(sb, "simpleName", n.simpleName).append(",");
            field(sb, "packageName", n.packageName).append(",");
            field(sb, "kind", n.kind).append(",");
            sb.append("\"isRoot\":").append(n.isRoot).append(",");
            sb.append("\"layer\":").append(n.layer).append(",");
            field(sb, "superClass", n.superClass).append(",");
            sb.append("\"interfaces\":").append(strArray(n.interfaces)).append(",");
            sb.append("\"methods\":[");
            for (int j = 0; j < n.methods.size(); j++) {
                if (j > 0) sb.append(",");
                MethodDto md = n.methods.get(j);
                sb.append("{");
                field(sb, "name", md.name).append(",");
                field(sb, "paramKey", md.paramKey).append(",");
                field(sb, "signature", md.signature).append(",");
                field(sb, "visibility", md.visibility).append(",");
                sb.append("\"isAbstract\":").append(md.isAbstract).append(",");
                sb.append("\"isStatic\":").append(md.isStatic).append(",");
                sb.append("\"isDefault\":").append(md.isDefault).append(",");
                field(sb, "originKind", md.originKind).append(",");
                field(sb, "originTypeSimple", md.originTypeSimple).append(",");
                field(sb, "originTypeInternal", md.originTypeInternal).append(",");
                sb.append("\"definingInterfaces\":").append(strArray(md.definingInterfaces)).append(",");
                sb.append("\"calls\":[");
                for (int k = 0; k < md.calls.size(); k++) {
                    if (k > 0) sb.append(",");
                    MethodCallDto c = md.calls.get(k);
                    sb.append("{");
                    field(sb, "targetInternal", c.targetInternal).append(",");
                    field(sb, "targetSimple", c.targetSimple).append(",");
                    field(sb, "targetMethod", c.targetMethod).append(",");
                    field(sb, "targetSig", c.targetSig).append(",");
                    sb.append("\"inHierarchy\":").append(c.inHierarchy);
                    sb.append("}");
                }
                sb.append("]}");
            }
            sb.append("]}");
        }
        sb.append("],");

        sb.append("\"edges\":[");
        for (int i = 0; i < m.edges.size(); i++) {
            if (i > 0) sb.append(",");
            UmlEdge e = m.edges.get(i);
            sb.append("{");
            field(sb, "from", e.from).append(",");
            field(sb, "to", e.to).append(",");
            field(sb, "kind", e.kind);
            sb.append("}");
        }
        sb.append("],");

        sb.append("\"calls\":[");
        for (int i = 0; i < m.calls.size(); i++) {
            if (i > 0) sb.append(",");
            CallEdgeDto c = m.calls.get(i);
            sb.append("{");
            field(sb, "from", c.from).append(",");
            field(sb, "to", c.to).append(",");
            field(sb, "fromMethod", c.fromMethod).append(",");
            field(sb, "toMethod", c.toMethod).append(",");
            field(sb, "fromSig", c.fromSig).append(",");
            field(sb, "toSig", c.toSig);
            sb.append("}");
        }
        sb.append("],");

        sb.append("\"matrixRows\":[");
        for (int i = 0; i < m.matrixRows.size(); i++) {
            if (i > 0) sb.append(",");
            MatrixRowDto r = m.matrixRows.get(i);
            sb.append("{");
            field(sb, "id", r.id).append(",");
            field(sb, "ownerInternal", r.ownerInternal).append(",");
            field(sb, "ownerSimple", r.ownerSimple).append(",");
            field(sb, "methodName", r.methodName).append(",");
            field(sb, "signature", r.signature).append(",");
            field(sb, "paramKey", r.paramKey).append(",");
            sb.append("\"cells\":{");
            int idx = 0;
            for (var entry : r.cells.entrySet()) {
                if (idx++ > 0) sb.append(",");
                sb.append(jsonStr(entry.getKey())).append(":{");
                field(sb, "status", entry.getValue().status).append(",");
                field(sb, "fromSimple", entry.getValue().fromSimple).append(",");
                sb.append("\"outgoingCalls\":").append(entry.getValue().outgoingCalls);
                sb.append("}");
            }
            sb.append("}}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static StringBuilder field(StringBuilder sb, String key, String val) {
        sb.append(jsonStr(key)).append(":").append(val == null ? "null" : jsonStr(val));
        return sb;
    }

    private static String strArray(List<String> list) {
        return "[" + list.stream().map(HierarchyInspector::jsonStr).collect(Collectors.joining(",")) + "]";
    }

    private static String jsonStr(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '<' -> sb.append("\\u003c");
                case '>' -> sb.append("\\u003e");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    // ==================== SELF-CONTAINED INTERACTIVE HTML REPORT ====================

    private static String buildHtmlReport(String title, String jsonData) {
        return """
                <!DOCTYPE html>
                <html lang="pt-BR">
                <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>Hierarquia Java — __TITLE__</title>
                <style>
                  :root {
                    --bg: #0f172a;
                    --panel: #1e293b;
                    --panel-2: #162033;
                    --border: #334155;
                    --text: #e2e8f0;
                    --muted: #94a3b8;
                    --iface: #38bdf8;
                    --iface-bg: rgba(56, 189, 248, 0.12);
                    --abs: #c084fc;
                    --abs-bg: rgba(192, 132, 252, 0.12);
                    --cls: #34d399;
                    --cls-bg: rgba(52, 211, 153, 0.12);
                    --root: #fbbf24;
                    --override: #f59e0b;
                    --call: #2dd4bf;
                    --accent: #6366f1;
                  }
                  * { box-sizing: border-box; }
                  html, body {
                    margin: 0; padding: 0; height: 100%; overflow: hidden;
                    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Inter, sans-serif;
                    background: var(--bg); color: var(--text);
                  }
                  .app { display: flex; flex-direction: column; height: 100vh; }

                  /* Topbar */
                  .topbar {
                    display: flex; align-items: center; gap: 12px; flex-wrap: wrap;
                    padding: 10px 16px; background: var(--panel); border-bottom: 1px solid var(--border);
                    z-index: 10;
                  }
                  .brand { font-weight: 700; font-size: 15px; display: flex; align-items: center; gap: 8px; }
                  .brand .badge-root {
                    background: rgba(251, 191, 36, 0.16); color: var(--root);
                    border: 1px solid rgba(251, 191, 36, 0.4);
                    padding: 2px 8px; border-radius: 6px; font-size: 13px; font-family: ui-monospace, monospace;
                  }
                  .tabs { display: flex; gap: 4px; background: var(--bg); padding: 3px; border-radius: 8px; }
                  .tab {
                    border: none; background: transparent; color: var(--muted);
                    padding: 6px 12px; border-radius: 6px; cursor: pointer; font-size: 13px; font-weight: 600;
                  }
                  .tab.active { background: var(--accent); color: #fff; }
                  .search {
                    background: var(--bg); border: 1px solid var(--border); color: var(--text);
                    padding: 6px 10px; border-radius: 6px; font-size: 13px; width: 220px;
                  }
                  .toggles { display: flex; align-items: center; gap: 12px; font-size: 12px; color: var(--muted); }
                  .toggles label { display: flex; align-items: center; gap: 5px; cursor: pointer; user-select: none; }
                  .spacer { flex: 1; }
                  .btn {
                    background: var(--panel-2); border: 1px solid var(--border); color: var(--text);
                    padding: 5px 10px; border-radius: 6px; cursor: pointer; font-size: 12px; font-weight: 600;
                  }
                  .btn:hover { border-color: var(--iface); color: #fff; }

                  /* Main area */
                  .main { display: flex; flex: 1; min-height: 0; position: relative; }
                  .view { flex: 1; min-width: 0; position: relative; overflow: hidden; display: none; }
                  .view.active { display: flex; flex-direction: column; }

                  /* UML Canvas */
                  #uml-container {
                    flex: 1; position: relative; overflow: hidden; cursor: grab;
                    background-image: radial-gradient(rgba(148, 163, 184, 0.14) 1px, transparent 1px);
                    background-size: 22px 22px;
                  }
                  #uml-container.dragging { cursor: grabbing; }
                  #uml-svg { width: 100%; height: 100%; display: block; }
                  .zoom-controls {
                    position: absolute; bottom: 16px; left: 16px; display: flex; gap: 6px; z-index: 5;
                  }
                  .legend {
                    position: absolute; top: 12px; left: 16px; display: flex; gap: 10px; flex-wrap: wrap; align-items: center;
                    background: rgba(15, 23, 42, 0.90); backdrop-filter: blur(6px);
                    border: 1px solid var(--border); border-radius: 8px; padding: 6px 12px; font-size: 11px; color: var(--muted);
                    max-width: calc(100% - 32px);
                  }
                  .legend-sep { width: 1px; height: 14px; background: var(--border); margin: 0 2px; }
                  .legend-sym { font-family: ui-monospace, monospace; font-weight: 700; color: var(--text); }
                  .legend-item { display: flex; align-items: center; gap: 5px; }
                  .dot { width: 9px; height: 9px; border-radius: 50%; display: inline-block; }

                  /* Side Inspector */
                  .inspector {
                    width: 390px; min-width: 390px; max-width: 42vw; flex-shrink: 0;
                    background: var(--panel); border-left: 1px solid var(--border);
                    display: flex; flex-direction: column; overflow: hidden; transition: width 0.15s, min-width 0.15s;
                  }
                  .inspector.collapsed { width: 0; min-width: 0; border-left: none; }
                  .inspector-header {
                    padding: 12px 14px; border-bottom: 1px solid var(--border);
                    display: flex; align-items: center; justify-content: space-between; gap: 8px;
                  }
                  .inspector-header > div { min-width: 0; flex: 1; }
                  .inspector-body {
                    flex: 1; overflow-y: auto; overflow-x: hidden; padding: 14px; font-size: 13px;
                    overflow-wrap: anywhere; word-break: break-word;
                  }
                  .inspector h3 { margin: 0; font-size: 15px; overflow-wrap: anywhere; word-break: break-word; }
                  .inspector .pkg { font-size: 11px; color: var(--muted); font-family: ui-monospace, monospace; margin-top: 2px; overflow-wrap: anywhere; word-break: break-all; }
                  .section-title {
                    font-size: 11px; text-transform: uppercase; letter-spacing: 0.06em;
                    color: var(--muted); margin: 16px 0 8px; font-weight: 700;
                  }
                  .pill {
                    display: inline-block; max-width: 100%; padding: 1px 6px; border-radius: 4px; font-size: 10px; font-weight: 700;
                    font-family: ui-monospace, monospace; vertical-align: middle; overflow-wrap: anywhere;
                  }
                  .pill-root { background: rgba(251, 191, 36, 0.2); color: #fcd34d; }
                  .pill-iface { background: rgba(56, 189, 248, 0.2); color: #7dd3fc; }
                  .pill-override { background: rgba(245, 158, 11, 0.22); color: #fbbf24; }
                  .pill-inherit { background: rgba(99, 102, 241, 0.22); color: #a5b4fc; }
                  .pill-own { background: rgba(148, 163, 184, 0.16); color: #cbd5e1; }
                  .pill-call { background: rgba(45, 212, 191, 0.16); color: #5eead4; }

                  .method-card {
                    background: var(--panel-2); border: 1px solid var(--border); border-radius: 6px;
                    padding: 8px 10px; margin-bottom: 6px; cursor: pointer;
                    overflow: hidden; overflow-wrap: anywhere; word-break: break-word;
                  }
                  .method-card:hover { border-color: var(--iface); }
                  .method-card.selected { border-color: var(--root); background: rgba(251, 191, 36, 0.07); }
                  .method-sig { font-family: ui-monospace, monospace; font-size: 12px; line-height: 1.4; overflow-wrap: anywhere; word-break: break-word; }
                  .method-meta { display: flex; gap: 6px; flex-wrap: wrap; margin-top: 5px; align-items: center; }
                  .call-list {
                    margin: 6px 0 0; padding-left: 16px; font-family: ui-monospace, monospace;
                    font-size: 11px; line-height: 1.45; color: #99f6e4;
                    overflow-wrap: anywhere; word-break: break-word;
                  }
                  .call-list li { margin: 3px 0; overflow-wrap: anywhere; word-break: break-word; }

                  /* Matrix View */
                  #matrix-view { overflow: auto; padding: 16px; gap: 12px; }
                  .matrix-toolbar { display: flex; align-items: center; gap: 10px; }
                  table.matrix {
                    border-collapse: collapse; font-size: 12px; width: max-content; min-width: 100%;
                    background: var(--panel); border: 1px solid var(--border);
                  }
                  table.matrix th, table.matrix td {
                    border: 1px solid var(--border); padding: 7px 10px; text-align: left;
                  }
                  table.matrix thead th {
                    position: sticky; top: 0; background: #1e293b; z-index: 2; font-weight: 700;
                  }
                  table.matrix th.col-class { text-align: center; min-width: 125px; }
                  table.matrix td.cell { text-align: center; cursor: pointer; font-weight: 600; font-size: 11px; }
                  table.matrix td.cell:hover { outline: 1px solid #fff; }
                  .st-DECLARES { background: rgba(56, 189, 248, 0.14); color: #7dd3fc; }
                  .st-IMPLEMENTS { background: rgba(52, 211, 153, 0.18); color: #6ee7b7; }
                  .st-OVERRIDE { background: rgba(245, 158, 11, 0.24); color: #fcd34d; }
                  .st-INHERITED { background: rgba(99, 102, 241, 0.14); color: #a5b4fc; }
                  .st-DEFAULT { background: rgba(192, 132, 252, 0.20); color: #d8b4fe; }
                  .st-NONE { color: #475569; }
                  .row-group-owner { font-family: ui-monospace, monospace; font-size: 11px; color: var(--iface); font-weight: 700; }

                  /* Mermaid View */
                  #mermaid-view { padding: 16px; gap: 10px; }
                  #mermaid-code {
                    flex: 1; width: 100%; background: var(--panel); color: #e2e8f0;
                    border: 1px solid var(--border); border-radius: 8px; padding: 14px;
                    font-family: ui-monospace, monospace; font-size: 12px; resize: none;
                  }

                  /* SVG node styling */
                  .node-group { cursor: pointer; }
                  .node-group.dimmed { opacity: 0.22; }
                  .edge-path.dimmed { opacity: 0.12; }
                  .method-row:hover rect.row-hover { fill: rgba(255,255,255,0.08); }
                </style>
                </head>
                <body>
                <div class="app">
                  <div class="topbar">
                    <div class="brand">
                      <span>Java Hierarchy Inspector</span>
                      <span class="badge-root" id="root-badge"></span>
                    </div>
                    <div class="tabs">
                      <button class="tab active" data-tab="uml">Diagrama UML</button>
                      <button class="tab" data-tab="matrix">Matriz de Métodos</button>
                      <button class="tab" data-tab="mermaid">Exportar Mermaid</button>
                    </div>
                    <div class="toggles">
                      <label><input type="checkbox" id="chk-own" checked> Próprios</label>
                      <label><input type="checkbox" id="chk-private"> Privados</label>
                      <label><input type="checkbox" id="chk-inherited"> Herdados</label>
                      <label><input type="checkbox" id="chk-calls"> Setas de Chamadas <span id="calls-count" style="opacity:0.75"></span></label>
                    </div>
                  </div>

                  <div class="main">
                    <!-- UML TAB -->
                    <div class="view active" id="uml-view">
                      <div id="uml-container">
                        <div class="legend">
                          <span class="legend-item"><span class="dot" style="background:var(--iface)"></span>Interface</span>
                          <span class="legend-item"><span class="dot" style="background:var(--abs)"></span>Abstrata</span>
                          <span class="legend-item"><span class="dot" style="background:var(--cls)"></span>Concreta</span>
                          <span class="legend-item"><span class="dot" style="background:var(--override)"></span>Override</span>
                          <span class="legend-item"><span class="dot" style="background:var(--call)"></span>Chamada (Call)</span>
                          <span class="legend-sep"></span>
                          <span class="legend-item"><span class="legend-sym">+</span> public</span>
                          <span class="legend-item"><span class="legend-sym">#</span> protected</span>
                          <span class="legend-item"><span class="legend-sym">-</span> private</span>
                          <span class="legend-item"><span class="legend-sym">~</span> package</span>
                        </div>
                        <svg id="uml-svg">
                          <defs>
                            <marker id="arrow-extends" viewBox="0 0 12 12" refX="11" refY="6" markerWidth="10" markerHeight="10" orient="auto-start-reverse">
                              <path d="M 1 1 L 11 6 L 1 11 z" fill="#0f172a" stroke="#94a3b8" stroke-width="1.5"/>
                            </marker>
                            <marker id="arrow-implements" viewBox="0 0 12 12" refX="11" refY="6" markerWidth="10" markerHeight="10" orient="auto-start-reverse">
                              <path d="M 1 1 L 11 6 L 1 11 z" fill="#0f172a" stroke="#38bdf8" stroke-width="1.5"/>
                            </marker>
                            <marker id="arrow-call" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="8" markerHeight="8" orient="auto">
                              <path d="M 0 1 L 9 5 L 0 9 z" fill="#2dd4bf"/>
                            </marker>
                          </defs>
                          <g id="viewport"></g>
                        </svg>
                        <div class="zoom-controls">
                          <button class="btn" id="zoom-in">+</button>
                          <button class="btn" id="zoom-out">−</button>
                          <button class="btn" id="zoom-fit">Fit</button>
                        </div>
                      </div>
                    </div>

                    <!-- MATRIX TAB -->
                    <div class="view" id="matrix-view">
                      <div class="matrix-toolbar">
                        <input id="search" class="search" type="search" placeholder="Filtrar método ou interface..." style="width:280px;" />
                      </div>
                      <div id="matrix-table-wrap"></div>
                    </div>

                    <!-- MERMAID TAB -->
                    <div class="view" id="mermaid-view">
                      <div style="display:flex; justify-content:space-between; align-items:center;">
                        <span style="font-size:13px; color:var(--muted);">Código Mermaid pronto para colar em README, PRs, GitHub, Notion ou VS Code:</span>
                        <button class="btn" id="btn-copy-mermaid">Copiar Mermaid</button>
                      </div>
                      <textarea id="mermaid-code" readonly></textarea>
                    </div>

                    <!-- INSPECTOR PANEL -->
                    <aside class="inspector" id="inspector">
                      <div class="inspector-header">
                        <div>
                          <h3 id="insp-title">Visão Geral</h3>
                          <div class="pkg" id="insp-sub"></div>
                        </div>
                        <button class="btn" id="btn-close-insp" title="Fechar painel">✕</button>
                      </div>
                      <div class="inspector-body" id="insp-body"></div>
                    </aside>
                  </div>
                </div>

                <script>
                const DATA = __JSON_DATA__;

                const state = {
                  selectedNodeId: null,
                  selectedMethodKey: null,
                  search: '',
                  showOwn: true,
                  showPrivate: false,
                  showInherited: false,
                  showCalls: false,
                  panX: 40,
                  panY: 60,
                  scale: 1
                };

                const nodeMap = new Map(DATA.nodes.map(n => [n.id, n]));
                document.getElementById('root-badge').textContent = DATA.rootSimpleName;
                document.getElementById('calls-count').textContent = `(${DATA.calls.length})`;

                // Tabs
                document.querySelectorAll('.tab').forEach(btn => {
                  btn.addEventListener('click', () => {
                    document.querySelectorAll('.tab').forEach(b => b.classList.remove('active'));
                    document.querySelectorAll('.view').forEach(v => v.classList.remove('active'));
                    btn.classList.add('active');
                    document.getElementById(btn.dataset.tab + '-view').classList.add('active');
                    if (btn.dataset.tab === 'matrix') renderMatrix();
                    if (btn.dataset.tab === 'mermaid') renderMermaid();
                  });
                });

                // Controls
                document.getElementById('search').addEventListener('input', e => {
                  state.search = e.target.value.trim().toLowerCase();
                  renderMatrix();
                });
                document.getElementById('chk-own').addEventListener('change', e => { state.showOwn = e.target.checked; renderAll(); });
                document.getElementById('chk-private').addEventListener('change', e => { state.showPrivate = e.target.checked; renderAll(); });
                document.getElementById('chk-inherited').addEventListener('change', e => { state.showInherited = e.target.checked; renderAll(); });
                document.getElementById('chk-calls').addEventListener('change', e => { state.showCalls = e.target.checked; renderAll(); });
                document.getElementById('btn-close-insp').addEventListener('click', () => {
                  document.getElementById('inspector').classList.toggle('collapsed');
                });
                document.getElementById('btn-copy-mermaid').addEventListener('click', () => {
                  const ta = document.getElementById('mermaid-code');
                  navigator.clipboard?.writeText(ta.value);
                  const btn = document.getElementById('btn-copy-mermaid');
                  btn.textContent = 'Copiado!';
                  setTimeout(() => btn.textContent = 'Copiar Mermaid', 1500);
                });

                function visibleMethodsOf(node) {
                  return node.methods.filter(m => {
                    if (!state.showPrivate && (m.visibility === 'private' || m.visibility === 'package')) return false;
                    if (!state.showInherited && (m.originKind === 'INHERITED' || m.originKind === 'INHERITED_DEFAULT')) return false;
                    if (!state.showOwn && m.originKind === 'OWN' && node.kind !== 'INTERFACE' && node.kind !== 'ABSTRACT_CLASS') return false;
                    return true;
                  });
                }

                function originTag(m, node) {
                  if (m.originKind === 'IMPLEMENTS_ROOT') return { text: m.originTypeSimple, cls: 'pill-root', color: '#fcd34d' };
                  if (m.originKind === 'IMPLEMENTS_INTERFACE' || m.originKind === 'IMPLEMENTS_ABSTRACT') return { text: m.originTypeSimple, cls: 'pill-iface', color: '#7dd3fc' };
                  if (m.originKind === 'OVERRIDES_CLASS' || m.originKind === 'OVERRIDES_DEFAULT') return { text: '↻ ' + m.originTypeSimple, cls: 'pill-override', color: '#fbbf24' };
                  if (m.originKind === 'INHERITED' || m.originKind === 'INHERITED_DEFAULT') return { text: '↑ ' + m.originTypeSimple, cls: 'pill-inherit', color: '#a5b4fc' };
                  if (node.kind === 'INTERFACE' && m.isDefault) return { text: 'default', cls: 'pill-inherit', color: '#d8b4fe' };
                  return { text: 'próprio', cls: 'pill-own', color: '#94a3b8' };
                }

                function visSymbol(v) {
                  if (v === 'public') return '+';
                  if (v === 'protected') return '#';
                  if (v === 'private') return '-';
                  return '~';
                }

                function kindColors(node) {
                  if (node.kind === 'INTERFACE') return { border: '#38bdf8', header: 'rgba(56, 189, 248, 0.16)', stereotype: '«interface»' };
                  if (node.kind === 'ABSTRACT_CLASS') return { border: '#c084fc', header: 'rgba(192, 132, 252, 0.16)', stereotype: '«abstract»' };
                  if (node.kind === 'ENUM') return { border: '#f472b6', header: 'rgba(244, 114, 182, 0.16)', stereotype: '«enum»' };
                  if (node.kind === 'RECORD') return { border: '#2dd4bf', header: 'rgba(45, 212, 191, 0.16)', stereotype: '«record»' };
                  return { border: '#34d399', header: 'rgba(52, 211, 153, 0.14)', stereotype: '«class»' };
                }

                function getRelatedNodeIds(nodeId) {
                  const set = new Set([nodeId]);
                  // Ancestors
                  const qUp = [nodeId];
                  while (qUp.length) {
                    const cur = qUp.shift();
                    DATA.edges.filter(e => e.from === cur).forEach(e => {
                      if (!set.has(e.to)) { set.add(e.to); qUp.push(e.to); }
                    });
                  }
                  // Descendants
                  const qDown = [nodeId];
                  while (qDown.length) {
                    const cur = qDown.shift();
                    DATA.edges.filter(e => e.to === cur).forEach(e => {
                      if (!set.has(e.from)) { set.add(e.from); qDown.push(e.from); }
                    });
                  }
                  if (state.showCalls) {
                    DATA.calls.forEach(c => {
                      if (c.from === nodeId) set.add(c.to);
                      if (c.to === nodeId) set.add(c.from);
                    });
                  }
                  return set;
                }

                // ==================== UML SVG RENDERER ====================

                const measureCanvas = document.createElement('canvas');
                const measureCtx = measureCanvas.getContext('2d');
                function measureTextWidth(text, font) {
                  measureCtx.font = font;
                  return measureCtx.measureText(String(text || '')).width;
                }

                let lastBounds = { width: 1000, height: 600 };

                function renderUml() {
                  const vp = document.getElementById('viewport');
                  vp.innerHTML = '';

                  // Group nodes by layer
                  const byLayer = new Map();
                  DATA.nodes.forEach(n => {
                    if (!byLayer.has(n.layer)) byLayer.set(n.layer, []);
                    byLayer.get(n.layer).push(n);
                  });
                  const layers = [...byLayer.keys()].sort((a, b) => a - b);

                  const MIN_BOX_W = 260;
                  const H_GAP = 36;
                  const V_GAP = 72;
                  const HEADER_H = 48;
                  const ROW_H = 22;
                  const PAD_B = 10;

                  const FONT_TITLE = '700 13px -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Inter, sans-serif';
                  const FONT_METHOD = '11px ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace';
                  const FONT_TAG = '9.5px ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace';

                  // Compute dynamic box dimensions so full class & method names never truncate
                  const layout = new Map();
                  const layerWidths = new Map();
                  const layerHeights = new Map();

                  layers.forEach(l => {
                    const list = byLayer.get(l);
                    let maxH = 0;
                    let totalW = 0;
                    list.forEach(n => {
                      const ms = visibleMethodsOf(n);
                      let w = Math.max(MIN_BOX_W, measureTextWidth(n.simpleName, FONT_TITLE) + 36);
                      ms.forEach(m => {
                        const tag = originTag(m, n);
                        const leftText = `${visSymbol(m.visibility)} ${m.name}()`;
                        const rowW = 24 + measureTextWidth(leftText, FONT_METHOD) + 20 + measureTextWidth(tag.text, FONT_TAG) + 14;
                        if (rowW > w) w = rowW;
                      });
                      w = Math.ceil(w);
                      const h = HEADER_H + Math.max(1, ms.length) * ROW_H + PAD_B;
                      layout.set(n.id, { node: n, methods: ms, w, h, x: 0, y: 0 });
                      totalW += w;
                      if (h > maxH) maxH = h;
                    });
                    layerWidths.set(l, totalW + Math.max(0, list.length - 1) * H_GAP);
                    layerHeights.set(l, maxH);
                  });

                  const maxTotalW = Math.max(...layerWidths.values(), 600);
                  let curY = 20;
                  layers.forEach(l => {
                    const list = byLayer.get(l);
                    const totalW = layerWidths.get(l);
                    let curX = (maxTotalW - totalW) / 2 + 20;
                    list.forEach(n => {
                      const box = layout.get(n.id);
                      box.x = curX;
                      box.y = curY;
                      curX += box.w + H_GAP;
                    });
                    curY += layerHeights.get(l) + V_GAP;
                  });

                  lastBounds = { width: maxTotalW + 40, height: curY + 20 };

                  // Highlight sets
                  let highlightedNodes = null;
                  if (state.selectedMethodKey) {
                    highlightedNodes = new Set();
                    DATA.nodes.forEach(n => {
                      if (n.methods.some(m => m.paramKey === state.selectedMethodKey)) highlightedNodes.add(n.id);
                    });
                  } else if (state.selectedNodeId) {
                    highlightedNodes = getRelatedNodeIds(state.selectedNodeId);
                  }

                  const svgNS = 'http://www.w3.org/2000/svg';
                  const edgesG = document.createElementNS(svgNS, 'g');
                  const nodesG = document.createElementNS(svgNS, 'g');
                  const callsG = document.createElementNS(svgNS, 'g');
                  vp.appendChild(edgesG);
                  vp.appendChild(nodesG);
                  vp.appendChild(callsG);

                  // Draw UML edges
                  DATA.edges.forEach(e => {
                    const from = layout.get(e.from);
                    const to = layout.get(e.to);
                    if (!from || !to) return;
                    const x1 = from.x + from.w / 2;
                    const y1 = from.y;
                    const x2 = to.x + to.w / 2;
                    const y2 = to.y + to.h;
                    const midY = (y1 + y2) / 2;

                    const path = document.createElementNS(svgNS, 'path');
                    path.setAttribute('d', `M ${x1} ${y1} C ${x1} ${midY}, ${x2} ${midY}, ${x2} ${y2}`);
                    path.setAttribute('fill', 'none');
                    path.setAttribute('stroke', e.kind === 'IMPLEMENTS' ? '#38bdf8' : '#94a3b8');
                    path.setAttribute('stroke-width', '1.6');
                    if (e.kind === 'IMPLEMENTS') path.setAttribute('stroke-dasharray', '6 4');
                    path.setAttribute('marker-end', e.kind === 'IMPLEMENTS' ? 'url(#arrow-implements)' : 'url(#arrow-extends)');
                    const dimmed = highlightedNodes && (!highlightedNodes.has(e.from) || !highlightedNodes.has(e.to));
                    path.setAttribute('class', 'edge-path' + (dimmed ? ' dimmed' : ''));
                    edgesG.appendChild(path);
                  });

                  // Draw Call Graph edges (optional toggle)
                  if (state.showCalls) {
                    const grouped = new Map();
                    DATA.calls.forEach(c => {
                      const k = c.from + '->' + c.to;
                      if (!grouped.has(k)) grouped.set(k, []);
                      grouped.get(k).push(c);
                    });
                    grouped.forEach((list) => {
                      const from = layout.get(list[0].from);
                      const to = layout.get(list[0].to);
                      if (!from || !to) return;
                      const x1 = from.x + from.w * 0.78;
                      const y1 = from.y;
                      const x2 = to.x + to.w * 0.78;
                      const y2 = to.y + to.h;
                      const ctrlX = Math.max(x1, x2) + 45;
                      const midY = (y1 + y2) / 2;
                      const path = document.createElementNS(svgNS, 'path');
                      path.setAttribute('d', `M ${x1} ${y1} C ${ctrlX} ${midY}, ${ctrlX} ${midY}, ${x2} ${y2}`);
                      path.setAttribute('fill', 'none');
                      path.setAttribute('stroke', '#2dd4bf');
                      path.setAttribute('stroke-width', '2');
                      path.setAttribute('stroke-dasharray', '5 3');
                      path.setAttribute('marker-end', 'url(#arrow-call)');
                      const dimmed = highlightedNodes && (!highlightedNodes.has(list[0].from) && !highlightedNodes.has(list[0].to));
                      path.setAttribute('class', 'edge-path' + (dimmed ? ' dimmed' : ''));
                      const titleEl = document.createElementNS(svgNS, 'title');
                      titleEl.textContent = list.map(c => `${c.fromMethod}() → ${c.toMethod}()`).join('\\n');
                      path.appendChild(titleEl);
                      callsG.appendChild(path);
                    });
                  }

                  // Draw Nodes
                  layout.forEach(box => {
                    const n = box.node;
                    const colors = kindColors(n);
                    const g = document.createElementNS(svgNS, 'g');
                    const isDimmed = highlightedNodes && !highlightedNodes.has(n.id);
                    g.setAttribute('class', 'node-group' + (isDimmed ? ' dimmed' : ''));
                    g.setAttribute('transform', `translate(${box.x}, ${box.y})`);

                    // Card bg
                    const rect = document.createElementNS(svgNS, 'rect');
                    rect.setAttribute('width', box.w);
                    rect.setAttribute('height', box.h);
                    rect.setAttribute('rx', '8');
                    rect.setAttribute('fill', '#1e293b');
                    rect.setAttribute('stroke', n.id === state.selectedNodeId ? '#fbbf24' : (n.isRoot ? '#fbbf24' : colors.border));
                    rect.setAttribute('stroke-width', n.id === state.selectedNodeId || n.isRoot ? '2.5' : '1.4');
                    g.appendChild(rect);

                    // Header bg
                    const header = document.createElementNS(svgNS, 'rect');
                    header.setAttribute('width', box.w);
                    header.setAttribute('height', HEADER_H);
                    header.setAttribute('rx', '8');
                    header.setAttribute('fill', colors.header);
                    g.appendChild(header);

                    // Header bottom divider
                    const line = document.createElementNS(svgNS, 'line');
                    line.setAttribute('x1', '0'); line.setAttribute('y1', HEADER_H);
                    line.setAttribute('x2', box.w); line.setAttribute('y2', HEADER_H);
                    line.setAttribute('stroke', colors.border); line.setAttribute('stroke-opacity', '0.45');
                    g.appendChild(line);

                    // Stereotype
                    const stereo = document.createElementNS(svgNS, 'text');
                    stereo.setAttribute('x', box.w / 2);
                    stereo.setAttribute('y', '16');
                    stereo.setAttribute('text-anchor', 'middle');
                    stereo.setAttribute('fill', colors.border);
                    stereo.setAttribute('font-size', '10');
                    stereo.setAttribute('font-family', 'ui-monospace, monospace');
                    stereo.textContent = colors.stereotype + (n.isRoot ? ' ★' : '');
                    g.appendChild(stereo);

                    // Class simple name
                    const nameTxt = document.createElementNS(svgNS, 'text');
                    nameTxt.setAttribute('x', box.w / 2);
                    nameTxt.setAttribute('y', '35');
                    nameTxt.setAttribute('text-anchor', 'middle');
                    nameTxt.setAttribute('fill', '#f8fafc');
                    nameTxt.setAttribute('font-size', '13');
                    nameTxt.setAttribute('font-weight', '700');
                    nameTxt.textContent = n.simpleName;
                    g.appendChild(nameTxt);

                    // Click header selects class
                    header.addEventListener('click', ev => {
                      ev.stopPropagation();
                      selectNode(n.id);
                    });
                    nameTxt.addEventListener('click', ev => {
                      ev.stopPropagation();
                      selectNode(n.id);
                    });

                    // Methods
                    if (box.methods.length === 0) {
                      const empty = document.createElementNS(svgNS, 'text');
                      empty.setAttribute('x', box.w / 2);
                      empty.setAttribute('y', HEADER_H + 17);
                      empty.setAttribute('text-anchor', 'middle');
                      empty.setAttribute('fill', '#64748b');
                      empty.setAttribute('font-size', '11');
                      empty.setAttribute('font-style', 'italic');
                      empty.textContent = '(sem métodos visíveis)';
                      g.appendChild(empty);
                    } else {
                      box.methods.forEach((m, idx) => {
                        const my = HEADER_H + idx * ROW_H + 4;
                        const mg = document.createElementNS(svgNS, 'g');
                        mg.setAttribute('class', 'method-row');

                        const rowBg = document.createElementNS(svgNS, 'rect');
                        rowBg.setAttribute('class', 'row-hover');
                        rowBg.setAttribute('x', '4');
                        rowBg.setAttribute('y', my);
                        rowBg.setAttribute('width', box.w - 8);
                        rowBg.setAttribute('height', ROW_H - 2);
                        rowBg.setAttribute('rx', '4');
                        const isSelectedMethod = state.selectedMethodKey && m.paramKey === state.selectedMethodKey;
                        rowBg.setAttribute('fill', isSelectedMethod ? 'rgba(251, 191, 36, 0.22)' : 'transparent');
                        mg.appendChild(rowBg);

                        const tag = originTag(m, n);

                        const dot = document.createElementNS(svgNS, 'circle');
                        dot.setAttribute('cx', '13');
                        dot.setAttribute('cy', my + 10);
                        dot.setAttribute('r', '3.5');
                        dot.setAttribute('fill', tag.color);
                        mg.appendChild(dot);

                        const mTxt = document.createElementNS(svgNS, 'text');
                        mTxt.setAttribute('x', '22');
                        mTxt.setAttribute('y', my + 14);
                        mTxt.setAttribute('fill', m.originKind.startsWith('INHERITED') ? '#94a3b8' : '#e2e8f0');
                        mTxt.setAttribute('font-size', '11');
                        mTxt.setAttribute('font-family', 'ui-monospace, monospace');
                        if (m.isAbstract && n.kind !== 'INTERFACE') mTxt.setAttribute('font-style', 'italic');
                        mTxt.textContent = `${visSymbol(m.visibility)} ${m.name}()`;
                        mg.appendChild(mTxt);

                        // Right-aligned origin badge text
                        const tagTxt = document.createElementNS(svgNS, 'text');
                        tagTxt.setAttribute('x', box.w - 10);
                        tagTxt.setAttribute('y', my + 14);
                        tagTxt.setAttribute('text-anchor', 'end');
                        tagTxt.setAttribute('fill', tag.color);
                        tagTxt.setAttribute('font-size', '9.5');
                        tagTxt.setAttribute('font-family', 'ui-monospace, monospace');
                        tagTxt.textContent = tag.text;
                        mg.appendChild(tagTxt);

                        const tip = document.createElementNS(svgNS, 'title');
                        tip.textContent = `${m.signature} [${tag.text}]${m.calls.length ? ' — chamado por ' + m.calls.length + ' método(s)' : ''}`;
                        mg.appendChild(tip);

                        mg.addEventListener('click', ev => {
                          ev.stopPropagation();
                          selectMethod(n.id, m.paramKey);
                        });
                        g.appendChild(mg);
                      });
                    }

                    g.addEventListener('click', () => selectNode(n.id));
                    nodesG.appendChild(g);
                  });

                  applyTransform();
                }

                // ==================== MATRIX RENDERER ====================

                function renderMatrix() {
                  const el = document.getElementById('matrix-table-wrap');
                  const classes = DATA.nodes;
                  const rows = DATA.matrixRows.filter(r => {
                    if (!state.search) return true;
                    return r.methodName.toLowerCase().includes(state.search)
                        || r.ownerSimple.toLowerCase().includes(state.search)
                        || r.signature.toLowerCase().includes(state.search);
                  });

                  const statusLabel = {
                    DECLARES: 'Declara',
                    IMPLEMENTS: 'Implementa',
                    OVERRIDE: 'Override',
                    INHERITED: 'Herda',
                    DEFAULT: 'Default'
                  };

                  let html = '<table class="matrix"><thead><tr><th>Origem (Contrato)</th><th>Método</th>';
                  classes.forEach(c => {
                    const colors = kindColors(c);
                    html += `<th class="col-class" style="border-top: 3px solid ${colors.border}; cursor:pointer;" data-node="${esc(c.id)}">
                      <div style="font-size:10px;color:${colors.border}">${colors.stereotype}</div>
                      <div>${esc(c.simpleName)}</div>
                    </th>`;
                  });
                  html += '</tr></thead><tbody>';

                  if (rows.length === 0) {
                    html += `<tr><td colspan="${classes.length + 2}" style="text-align:center;color:var(--muted);padding:24px;">Nenhum método de contrato encontrado.</td></tr>`;
                  } else {
                    rows.forEach(r => {
                      html += `<tr>
                        <td class="row-group-owner">${esc(r.ownerSimple)}</td>
                        <td style="font-family:ui-monospace,monospace;font-size:11.5px;">${esc(r.signature)}</td>`;
                      classes.forEach(c => {
                        const cell = r.cells[c.id];
                        if (!cell) {
                          html += '<td class="cell st-NONE">—</td>';
                        } else {
                          const sub = cell.status === 'INHERITED' && cell.fromSimple
                            ? `<div style="font-size:9px;opacity:0.8">de ${esc(cell.fromSimple)}</div>`
                            : (cell.status === 'OVERRIDE' && cell.fromSimple
                              ? `<div style="font-size:9px;opacity:0.85">de ${esc(cell.fromSimple)}</div>`
                              : '');
                          const callsBadge = cell.outgoingCalls > 0
                            ? `<div style="font-size:9px;color:#5eead4;" title="Chamado por ${cell.outgoingCalls} método(s) no projeto">↙ ${cell.outgoingCalls}</div>` : '';
                          html += `<td class="cell st-${cell.status}" data-node="${esc(c.id)}" data-method="${esc(r.paramKey)}">
                            ${statusLabel[cell.status] || cell.status}${sub}${callsBadge}
                          </td>`;
                        }
                      });
                      html += '</tr>';
                    });
                  }
                  html += '</tbody></table>';
                  el.innerHTML = html;

                  el.querySelectorAll('th[data-node]').forEach(th => {
                    th.addEventListener('click', () => selectNode(th.dataset.node));
                  });
                  el.querySelectorAll('td[data-node]').forEach(td => {
                    td.addEventListener('click', () => selectMethod(td.dataset.node, td.dataset.method));
                  });
                }

                // ==================== MERMAID EXPORT ====================

                function renderMermaid() {
                  const lines = ['classDiagram'];
                  const safeId = s => s.replace(/[^a-zA-Z0-9_]/g, '_');

                  DATA.nodes.forEach(n => {
                    const id = safeId(n.simpleName);
                    lines.push(`    class ${id} {`);
                    if (n.kind === 'INTERFACE') lines.push('        <<interface>>');
                    else if (n.kind === 'ABSTRACT_CLASS') lines.push('        <<abstract>>');
                    visibleMethodsOf(n).forEach(m => {
                      const tag = originTag(m, n);
                      lines.push(`        ${visSymbol(m.visibility)}${m.name}() [${tag.text}]`);
                    });
                    lines.push('    }');
                  });
                  lines.push('');
                  DATA.edges.forEach(e => {
                    const from = nodeMap.get(e.from);
                    const to = nodeMap.get(e.to);
                    if (!from || !to) return;
                    const arrow = e.kind === 'IMPLEMENTS' ? '<|..' : '<|--';
                    lines.push(`    ${safeId(to.simpleName)} ${arrow} ${safeId(from.simpleName)}`);
                  });
                  if (state.showCalls && DATA.calls.length) {
                    lines.push('');
                    const seen = new Set();
                    DATA.calls.forEach(c => {
                      const k = `${c.from}->${c.to}:${c.toMethod}`;
                      if (seen.has(k)) return;
                      seen.add(k);
                      const from = nodeMap.get(c.from);
                      const to = nodeMap.get(c.to);
                      if (from && to) {
                        lines.push(`    ${safeId(from.simpleName)} ..> ${safeId(to.simpleName)} : ${c.toMethod}()`);
                      }
                    });
                  }
                  document.getElementById('mermaid-code').value = lines.join('\\n');
                }

                // ==================== INSPECTOR PANEL ====================

                function selectNode(nodeId) {
                  state.selectedNodeId = nodeId;
                  state.selectedMethodKey = null;
                  document.getElementById('inspector').classList.remove('collapsed');
                  renderAll();
                }

                function selectMethod(nodeId, paramKey) {
                  state.selectedNodeId = nodeId;
                  state.selectedMethodKey = paramKey;
                  document.getElementById('inspector').classList.remove('collapsed');
                  renderAll();
                }

                function renderInspector() {
                  const titleEl = document.getElementById('insp-title');
                  const subEl = document.getElementById('insp-sub');
                  const bodyEl = document.getElementById('insp-body');

                  if (!state.selectedNodeId) {
                    titleEl.textContent = DATA.rootSimpleName;
                    subEl.textContent = DATA.rootFqn;
                    const counts = { INTERFACE: 0, ABSTRACT_CLASS: 0, CONCRETE_CLASS: 0 };
                    DATA.nodes.forEach(n => {
                      if (n.kind === 'INTERFACE') counts.INTERFACE++;
                      else if (n.kind === 'ABSTRACT_CLASS') counts.ABSTRACT_CLASS++;
                      else counts.CONCRETE_CLASS++;
                    });
                    bodyEl.innerHTML = `
                      <div style="color:var(--muted);line-height:1.5;">
                        Clique em qualquer <b>classe</b> ou <b>método</b> no diagrama (ou na matriz) para inspecionar herança, overrides e chamadas.
                      </div>
                      <div class="section-title">Resumo da Hierarquia</div>
                      <div class="method-card">Interfaces: <b>${counts.INTERFACE}</b></div>
                      <div class="method-card">Classes Abstratas: <b>${counts.ABSTRACT_CLASS}</b></div>
                      <div class="method-card">Classes Concretas: <b>${counts.CONCRETE_CLASS}</b></div>
                      <div class="method-card">Relações UML: <b>${DATA.edges.length}</b></div>
                      <div class="method-card">Chamadas internas mapeadas: <b>${DATA.calls.length}</b></div>
                      <div class="section-title">Classes na Hierarquia</div>
                      ${DATA.nodes.map(n => `
                        <div class="method-card" onclick="selectNode('${esc(n.id)}')">
                          <div class="method-sig"><b>${esc(n.simpleName)}</b></div>
                          <div class="method-meta">
                            <span class="pill ${n.kind === 'INTERFACE' ? 'pill-iface' : (n.kind === 'ABSTRACT_CLASS' ? 'pill-inherit' : 'pill-own')}">${n.kind}</span>
                            <span style="font-size:11px;color:var(--muted)">${n.methods.length} métodos</span>
                          </div>
                        </div>
                      `).join('')}
                    `;
                    return;
                  }

                  const node = nodeMap.get(state.selectedNodeId);
                  if (!node) return;
                  titleEl.textContent = node.simpleName;
                  subEl.textContent = node.fqn;

                  let html = '';
                  if (node.superClass && nodeMap.has(node.superClass)) {
                    const sup = nodeMap.get(node.superClass);
                    html += `<div style="margin-bottom:6px;font-size:12px;">extends <a href="#" style="color:var(--abs)" onclick="selectNode('${esc(sup.id)}');return false;">${esc(sup.simpleName)}</a></div>`;
                  }
                  if (node.interfaces.length) {
                    const links = node.interfaces.map(id => {
                      const inf = nodeMap.get(id);
                      return inf ? `<a href="#" style="color:var(--iface)" onclick="selectNode('${esc(inf.id)}');return false;">${esc(inf.simpleName)}</a>` : id;
                    }).join(', ');
                    html += `<div style="margin-bottom:8px;font-size:12px;">${node.kind === 'INTERFACE' ? 'extends' : 'implements'} ${links}</div>`;
                  }

                  // Incoming calls to this class
                  const incoming = DATA.calls.filter(c => c.to === node.id);
                  if (incoming.length) {
                    html += `<div class="section-title">Quem chama esta classe (${incoming.length})</div>`;
                    incoming.forEach(c => {
                      const caller = nodeMap.get(c.from);
                      html += `<div class="method-card" onclick="selectNode('${esc(c.from)}')">
                        <div class="method-sig">${esc(caller ? caller.simpleName : c.from)}.${esc(c.fromMethod)}() → <b>${esc(c.toMethod)}()</b></div>
                      </div>`;
                    });
                  }

                  // Methods (respecting topbar filters)
                  const visMethods = visibleMethodsOf(node);
                  const hiddenCount = node.methods.length - visMethods.length;
                  html += `<div class="section-title">Métodos (${visMethods.length}${hiddenCount > 0 ? ` de ${node.methods.length}` : ''})</div>`;
                  if (visMethods.length === 0) {
                    html += `<div style="color:var(--muted);font-size:12px;font-style:italic;">Nenhum método visível com os filtros atuais.</div>`;
                  }
                  visMethods.forEach(m => {
                    const tag = originTag(m, node);
                    const isSel = state.selectedMethodKey === m.paramKey;
                    html += `<div class="method-card ${isSel ? 'selected' : ''}" onclick="selectMethod('${esc(node.id)}', '${esc(m.paramKey)}')">
                      <div class="method-sig">${visSymbol(m.visibility)} ${esc(m.signature)}</div>
                      <div class="method-meta">
                        <span class="pill ${tag.cls}">${esc(tag.text)}</span>
                        <span class="pill pill-own">${esc(m.visibility)}</span>
                        ${m.calls.length ? `<span class="pill pill-call" title="Quem chama este método no projeto (sem testes)">↙ ${m.calls.length} chamador${m.calls.length > 1 ? 'es' : ''}</span>` : ''}
                      </div>`;
                    if (m.calls.length) {
                      html += '<ul class="call-list">';
                      m.calls.forEach(c => {
                        html += `<li>${esc(c.targetSimple)} → ${esc(c.targetSig)}${c.inHierarchy ? ' ★' : ''}</li>`;
                      });
                      html += '</ul>';
                    }
                    html += '</div>';
                  });

                  bodyEl.innerHTML = html;
                }

                // ==================== PAN & ZOOM ====================

                const container = document.getElementById('uml-container');
                let isDragging = false, didDrag = false, downX = 0, downY = 0, dragStartX = 0, dragStartY = 0;

                function applyTransform() {
                  document.getElementById('viewport')
                    .setAttribute('transform', `translate(${state.panX}, ${state.panY}) scale(${state.scale})`);
                }

                function fitToScreen() {
                  const rect = container.getBoundingClientRect();
                  if (!rect.width || !rect.height) return;
                  const sx = (rect.width - 60) / lastBounds.width;
                  const sy = (rect.height - 80) / lastBounds.height;
                  state.scale = Math.max(0.25, Math.min(1.15, Math.min(sx, sy)));
                  state.panX = (rect.width - lastBounds.width * state.scale) / 2;
                  state.panY = 48;
                  applyTransform();
                }

                container.addEventListener('mousedown', e => {
                  if (e.target.closest('.node-group') || e.target.closest('.zoom-controls') || e.target.closest('.legend')) return;
                  isDragging = true;
                  didDrag = false;
                  downX = e.clientX;
                  downY = e.clientY;
                  container.classList.add('dragging');
                  dragStartX = e.clientX - state.panX;
                  dragStartY = e.clientY - state.panY;
                });
                window.addEventListener('mousemove', e => {
                  if (!isDragging) return;
                  if (Math.hypot(e.clientX - downX, e.clientY - downY) > 4) didDrag = true;
                  state.panX = e.clientX - dragStartX;
                  state.panY = e.clientY - dragStartY;
                  applyTransform();
                });
                window.addEventListener('mouseup', () => {
                  if (!isDragging) return;
                  isDragging = false;
                  container.classList.remove('dragging');
                  if (!didDrag && (state.selectedNodeId || state.selectedMethodKey)) {
                    state.selectedNodeId = null;
                    state.selectedMethodKey = null;
                    renderAll();
                  }
                });
                container.addEventListener('wheel', e => {
                  e.preventDefault();
                  const delta = e.deltaY < 0 ? 1.1 : 0.9;
                  const rect = container.getBoundingClientRect();
                  const mx = e.clientX - rect.left;
                  const my = e.clientY - rect.top;
                  const newScale = Math.max(0.18, Math.min(2.5, state.scale * delta));
                  state.panX = mx - (mx - state.panX) * (newScale / state.scale);
                  state.panY = my - (my - state.panY) * (newScale / state.scale);
                  state.scale = newScale;
                  applyTransform();
                }, { passive: false });

                document.getElementById('zoom-in').addEventListener('click', () => { state.scale = Math.min(2.5, state.scale * 1.2); applyTransform(); });
                document.getElementById('zoom-out').addEventListener('click', () => { state.scale = Math.max(0.18, state.scale / 1.2); applyTransform(); });
                document.getElementById('zoom-fit').addEventListener('click', fitToScreen);

                function truncate(s, max) { return s.length > max ? s.slice(0, max - 1) + '…' : s; }
                function esc(s) {
                  return String(s ?? '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
                }

                function renderAll() {
                  renderUml();
                  renderInspector();
                  if (document.getElementById('matrix-view').classList.contains('active')) renderMatrix();
                  if (document.getElementById('mermaid-view').classList.contains('active')) renderMermaid();
                }

                renderAll();
                setTimeout(fitToScreen, 30);
                </script>
                </body>
                </html>
                """
                .replace("__TITLE__", title)
                .replace("__JSON_DATA__", jsonData);
    }
}
