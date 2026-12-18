import com.sun.source.tree.*;
import com.sun.source.util.*;

import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/**
 * Builds a static call graph of a Java source tree with the JDK's own compiler, so every call is
 * resolved to the exact method javac would bind it to (overloads, inherited methods, method references).
 *
 * Usage: java StaticCallGraph.java <repoRoot> <classpathFile> <out.json> <srcDir>...
 *
 * Output: nodes (project methods, constructors, lambdas and boundary calls such as HTTP, process and
 * file I/O), edges with the call-site line, and entry points (HTTP routes, model tools, scheduled jobs,
 * Spring/messaging annotations, JUnit tests, main methods).
 */
public class StaticCallGraph {

    /** Calls leaving the project that a reviewer cares about. {class or package prefix, method or "*"}. */
    static final String[][] BOUNDARIES = {
            {"java.net.http.HttpClient", "send"}, {"java.net.http.HttpClient", "sendAsync"},
            {"java.lang.ProcessBuilder", "start"},
            {"java.nio.file.Files", "*"},
            {"java.nio.channels.FileChannel", "lock"}, {"java.nio.channels.FileChannel", "tryLock"},
            {"io.netty.channel.", "writeAndFlush"},
            {"java.sql.", "*"}, {"javax.sql.", "*"},
            {"io.lettuce.", "*"},
            {"org.springframework.web.client.", "*"}, {"org.springframework.kafka.core.", "*"},
            {"org.springframework.jdbc.core.", "*"},
    };

    /** Method calls that register an HTTP route: (verb, "path", handler). */
    static final Set<String> ROUTE_REGISTRARS = Set.of("addRoute");
    /** Constructors whose first argument names a model-callable tool and whose last argument is its handler. */
    static final Set<String> TOOL_CLASSES = Set.of("Tool");
    static final Set<String> SCHEDULERS = Set.of("scheduleAtFixedRate", "scheduleWithFixedDelay", "schedule");
    static final Map<String, String> SPRING_HTTP = Map.of(
            "GetMapping", "GET", "PostMapping", "POST", "PutMapping", "PUT",
            "DeleteMapping", "DELETE", "PatchMapping", "PATCH", "RequestMapping", "*");
    static final Set<String> MESSAGE_LISTENERS = Set.of(
            "KafkaListener", "RabbitListener", "JmsListener", "SqsListener", "StreamListener", "EventListener");
    static final Set<String> JUNIT = Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestFactory");

    final Path root;
    final Trees trees;
    final Types types;
    final Elements elements;
    final Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
    final Map<String, List<Map<String, Object>>> edges = new LinkedHashMap<>();
    final List<Map<String, Object>> entries = new ArrayList<>();
    final Map<String, ExecutableElement> methodElements = new LinkedHashMap<>();
    final List<TypeElement> projectTypes = new ArrayList<>();
    final Set<String> testFiles = new HashSet<>();

    StaticCallGraph(Path root, JavacTask task) {
        this.root = root;
        this.trees = Trees.instance(task);
        this.types = task.getTypes();
        this.elements = task.getElements();
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 4) {
            System.err.println("usage: java StaticCallGraph.java <repoRoot> <classpathFile> <out.json> <srcDir>...");
            System.exit(2);
        }
        Path root = Path.of(args[0]).toAbsolutePath().normalize();
        String cp = Files.readString(Path.of(args[1])).trim();
        Path out = Path.of(args[2]);
        List<Path> files = new ArrayList<>();
        Set<String> testFiles = new HashSet<>();
        for (int i = 3; i < args.length; i++) {
            Path dir = root.resolve(args[i]);
            if (!Files.isDirectory(dir)) continue;
            boolean isTest = args[i].replace('\\', '/').contains("/test/");
            try (Stream<Path> s = Files.walk(dir)) {
                s.filter(p -> p.toString().endsWith(".java")).sorted().forEach(p -> {
                    files.add(p);
                    if (isTest) testFiles.add(p.toAbsolutePath().normalize().toString());
                });
            }
        }

        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        StandardJavaFileManager fm = jc.getStandardFileManager(diags, null, StandardCharsets.UTF_8);
        List<String> opts = List.of("-proc:none", "-classpath", cp, "-XDshould-stop.ifError=FLOW", "-implicit:none");
        JavacTask task = (JavacTask) jc.getTask(null, fm, diags, opts, null, fm.getJavaFileObjectsFromPaths(files));
        Iterable<? extends CompilationUnitTree> units = task.parse();
        task.analyze();
        long errors = diags.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).count();
        if (errors > 0) {
            System.err.println("warning: " + errors + " compile errors; calls in broken code may be missing. First:");
            diags.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).limit(3)
                    .forEach(d -> System.err.println("  " + d));
        }

        StaticCallGraph g = new StaticCallGraph(root, task);
        g.testFiles.addAll(testFiles);
        for (CompilationUnitTree cu : units) {
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitClass(ClassTree tree, Void v) {
                    if (g.trees.getElement(getCurrentPath()) instanceof TypeElement te) g.projectTypes.add(te);
                    return super.visitClass(tree, v);
                }
            }.scan(cu, null);
        }
        for (CompilationUnitTree cu : units) {
            g.new Scanner(cu).scan(cu, null);
        }
        g.addDispatchEdges();
        g.pruneEdges();

        Files.createDirectories(out.toAbsolutePath().getParent());
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("root", root.toString().replace('\\', '/'));
        doc.put("generatedFrom", files.size() + " source files");
        doc.put("nodes", g.nodes);
        doc.put("edges", g.edges);
        doc.put("entries", g.entries);
        Files.writeString(out, Json.write(doc), StandardCharsets.UTF_8);
        long edgeCount = g.edges.values().stream().mapToLong(List::size).sum();
        System.out.printf("static: %d files, %d nodes, %d edges, %d entry points -> %s%n",
                files.size(), g.nodes.size(), edgeCount, g.entries.size(), out);
    }

    // ---- ids -------------------------------------------------------------------------------------------

    String binaryName(TypeElement t) {
        return elements.getBinaryName(t).toString();
    }

    String typeLabel(TypeMirror t) {
        TypeMirror e = types.erasure(t);
        if (e instanceof ArrayType a) return typeLabel(a.getComponentType()) + "[]";
        if (e instanceof DeclaredType d) return d.asElement().getSimpleName().toString();
        return e.toString();
    }

    String methodId(ExecutableElement m) {
        TypeElement owner = (TypeElement) m.getEnclosingElement();
        StringJoiner params = new StringJoiner(",", "(", ")");
        for (VariableElement p : m.getParameters()) params.add(typeLabel(p.asType()));
        return binaryName(owner) + "#" + m.getSimpleName() + params;
    }

    String externalId(ExecutableElement m) {
        TypeElement owner = (TypeElement) m.getEnclosingElement();
        String cls = owner.getQualifiedName().toString();
        String name = m.getSimpleName().toString();
        for (String[] b : BOUNDARIES) {
            if (cls.startsWith(b[0]) && (b[1].equals("*") || b[1].equals(name))) {
                return "ext:" + cls + "#" + name;
            }
        }
        return null;
    }

    // ---- graph building ----------------------------------------------------------------------------------

    void addEdge(String from, String to, String kind, long line) {
        if (from == null || to == null) return;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("to", to);
        e.put("kind", kind);
        e.put("line", line);
        edges.computeIfAbsent(from, k -> new ArrayList<>()).add(e);
    }

    void addCall(String from, Element target, String kind, long line) {
        if (!(target instanceof ExecutableElement m)) return;
        String ext = externalId(m);
        if (ext != null) {
            nodes.computeIfAbsent(ext, k -> {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("kind", "external");
                n.put("cls", ((TypeElement) m.getEnclosingElement()).getQualifiedName().toString());
                n.put("method", m.getSimpleName().toString());
                return n;
            });
            addEdge(from, ext, kind, line);
        } else {
            addEdge(from, methodId(m), kind, line);
        }
    }

    /** Interface/abstract/overridable calls may land in any project override (class hierarchy analysis). */
    void addDispatchEdges() {
        for (Map.Entry<String, ExecutableElement> me : methodElements.entrySet()) {
            ExecutableElement m = me.getValue();
            if (m.getKind() != ElementKind.METHOD) continue;
            Set<Modifier> mods = m.getModifiers();
            if (mods.contains(Modifier.STATIC) || mods.contains(Modifier.PRIVATE) || mods.contains(Modifier.FINAL)) continue;
            TypeElement owner = (TypeElement) m.getEnclosingElement();
            // Callback interfaces (RouteHandler, ...) are filled by whatever the entry point passed in;
            // following every implementation would make each route reach every other route's handler.
            if (owner.getAnnotation(FunctionalInterface.class) != null) continue;
            TypeMirror ownerType = types.erasure(owner.asType());
            for (TypeElement sub : projectTypes) {
                if (sub.equals(owner) || !types.isSubtype(types.erasure(sub.asType()), ownerType)) continue;
                for (Element member : sub.getEnclosedElements()) {
                    if (member instanceof ExecutableElement cm && cm.getKind() == ElementKind.METHOD
                            && elements.overrides(cm, m, sub)) {
                        addEdge(me.getKey(), methodId(cm), "dispatch", 0);
                    }
                }
            }
        }
    }

    /** Keep only edges into code we have source for (or boundary calls); drop duplicates. */
    void pruneEdges() {
        for (List<Map<String, Object>> list : edges.values()) {
            Set<String> seen = new HashSet<>();
            list.removeIf(e -> !nodes.containsKey((String) e.get("to"))
                    || !seen.add(e.get("to") + "|" + e.get("kind") + "|" + e.get("line")));
        }
        edges.values().removeIf(List::isEmpty);
    }

    void addEntry(String id, String kind, String label, String file, long line, List<String> targets) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", id);
        e.put("kind", kind);
        e.put("label", label);
        e.put("file", file);
        e.put("line", line);
        e.put("targets", new ArrayList<>(new LinkedHashSet<>(targets)));
        if (testFiles.contains(root.resolve(file).normalize().toString())) e.put("test", true);
        entries.add(e);
    }

    // ---- per-file scan ------------------------------------------------------------------------------------

    final class Scanner extends TreePathScanner<Void, Void> {
        final CompilationUnitTree cu;
        final String file;
        final boolean isTest;
        final Deque<String> owners = new ArrayDeque<>();
        final Deque<String> classPrefixes = new ArrayDeque<>();

        Scanner(CompilationUnitTree cu) {
            this.cu = cu;
            Path abs = Path.of(cu.getSourceFile().toUri()).toAbsolutePath().normalize();
            this.file = root.relativize(abs).toString().replace('\\', '/');
            this.isTest = testFiles.contains(abs.toString());
        }

        long line(Tree t) {
            long pos = trees.getSourcePositions().getStartPosition(cu, t);
            return pos < 0 ? 0 : cu.getLineMap().getLineNumber(pos);
        }

        long col(Tree t) {
            long pos = trees.getSourcePositions().getStartPosition(cu, t);
            return pos < 0 ? 0 : cu.getLineMap().getColumnNumber(pos);
        }

        String lambdaId(String owner, Tree lambda) {
            return owner + "$lambda@L" + line(lambda) + ":" + col(lambda);
        }

        Map<String, Object> node(String id, String kind, String cls, String method, long line) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("kind", kind);
            n.put("cls", cls);
            n.put("method", method);
            n.put("file", file);
            n.put("line", line);
            if (isTest) n.put("test", true);
            nodes.put(id, n);
            return n;
        }

        @Override
        public Void visitClass(ClassTree tree, Void v) {
            Element el = trees.getElement(getCurrentPath());
            if (!(el instanceof TypeElement type)) return super.visitClass(tree, v);
            String bin = binaryName(type);
            String prefix = "";
            for (AnnotationTree at : tree.getModifiers().getAnnotations()) {
                if (simpleName(at).equals("RequestMapping")) {
                    String p = annotationValue(at, "value", "path");
                    if (p != null) prefix = p;
                }
            }
            classPrefixes.push(prefix);
            String init = bin + "#<fields>()";
            node(init, "init", bin, "<field initializers>", line(tree));
            owners.push(init);
            super.visitClass(tree, v);
            owners.pop();
            classPrefixes.pop();
            return null;
        }

        @Override
        public Void visitMethod(MethodTree tree, Void v) {
            Element el = trees.getElement(getCurrentPath());
            if (!(el instanceof ExecutableElement m)) return super.visitMethod(tree, v);
            String id = methodId(m);
            TypeElement owner = (TypeElement) m.getEnclosingElement();
            String kind = m.getKind() == ElementKind.CONSTRUCTOR ? "ctor"
                    : tree.getBody() == null ? "abstract" : "method";
            String name = m.getKind() == ElementKind.CONSTRUCTOR ? "<init>" : m.getSimpleName().toString();
            Map<String, Object> n = node(id, kind, binaryName(owner), name, line(tree));
            StringJoiner sig = new StringJoiner(", ", "(", ")");
            for (VariableElement p : m.getParameters()) sig.add(typeLabel(p.asType()) + " " + p.getSimpleName());
            n.put("sig", sig.toString());
            methodElements.put(id, m);
            discoverAnnotatedEntry(tree, m, id);
            owners.push(id);
            super.visitMethod(tree, v);
            owners.pop();
            return null;
        }

        @Override
        public Void visitLambdaExpression(LambdaExpressionTree tree, Void v) {
            String owner = owners.peek();
            String id = lambdaId(owner, tree);
            Map<String, Object> ownerNode = nodes.get(owner);
            String cls = ownerNode != null ? (String) ownerNode.get("cls") : "?";
            String ownerMethod = ownerNode != null ? (String) ownerNode.get("method") : "?";
            node(id, "lambda", cls, ownerMethod + " λ", line(tree)).put("owner", owner);
            addEdge(owner, id, "lambda", line(tree));
            owners.push(id);
            super.visitLambdaExpression(tree, v);
            owners.pop();
            return null;
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree tree, Void v) {
            Element target = trees.getElement(getCurrentPath());
            addCall(owners.peek(), target, "call", line(tree));
            if (target instanceof ExecutableElement m) {
                String name = m.getSimpleName().toString();
                List<? extends ExpressionTree> args = tree.getArguments();
                if (ROUTE_REGISTRARS.contains(name) && args.size() >= 3) {
                    String verb = lastSegment(args.get(0).toString());
                    String path = constString(args.get(1));
                    if (path != null) {
                        String id = "http:" + verb + " " + path;
                        addEntry(id, "http", verb + " " + path, file, line(tree), handlerTargets(args.get(2)));
                    }
                } else if (SCHEDULERS.contains(name) && !args.isEmpty()
                        && isSubtypeOf(m.getEnclosingElement(), "java.util.concurrent.ScheduledExecutorService")) {
                    String ownerLabel = shortOwner(owners.peek());
                    String id = "scheduled:" + ownerLabel + "@L" + line(tree);
                    addEntry(id, "scheduled", name + " in " + ownerLabel, file, line(tree), handlerTargets(args.get(0)));
                }
            }
            return super.visitMethodInvocation(tree, v);
        }

        @Override
        public Void visitNewClass(NewClassTree tree, Void v) {
            Element target = trees.getElement(getCurrentPath());
            addCall(owners.peek(), target, "new", line(tree));
            if (target instanceof ExecutableElement ctor) {
                String cls = ctor.getEnclosingElement().getSimpleName().toString();
                List<? extends ExpressionTree> args = tree.getArguments();
                if (TOOL_CLASSES.contains(cls) && args.size() >= 2) {
                    String toolName = constString(args.get(0));
                    if (toolName != null) {
                        int handlerIndex = args.size() - 1;
                        List<? extends VariableElement> params = ctor.getParameters();
                        for (int i = 0; i < params.size() && i < args.size(); i++) {
                            String pt = types.erasure(params.get(i).asType()).toString();
                            if (pt.equals("java.util.function.BiFunction") || pt.equals("java.util.function.Function")) {
                                handlerIndex = i;
                                break;
                            }
                        }
                        addEntry("tool:" + toolName, "tool", toolName, file, line(tree),
                                handlerTargets(args.get(handlerIndex)));
                    }
                }
            }
            if (tree.getClassBody() != null) {
                TreePath bodyPath = new TreePath(getCurrentPath(), tree.getClassBody());
                for (Tree member : tree.getClassBody().getMembers()) {
                    if (member instanceof MethodTree mt) {
                        Element me = trees.getElement(new TreePath(bodyPath, mt));
                        if (me instanceof ExecutableElement em && em.getKind() == ElementKind.METHOD) {
                            addEdge(owners.peek(), methodId(em), "anon", line(mt));
                        }
                    }
                }
            }
            return super.visitNewClass(tree, v);
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree tree, Void v) {
            addCall(owners.peek(), trees.getElement(getCurrentPath()), "ref", line(tree));
            return super.visitMemberReference(tree, v);
        }

        // ---- entry helpers ----

        /** Project code a handler expression hands control to: calls, method refs, lambdas, handler objects. */
        List<String> handlerTargets(ExpressionTree expr) {
            List<String> out = new ArrayList<>();
            String owner = owners.peek();
            TreePath exprPath = new TreePath(getCurrentPath(), expr);
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitLambdaExpression(LambdaExpressionTree t, Void x) {
                    out.add(lambdaId(owner, t));
                    return null;
                }

                @Override
                public Void visitMethodInvocation(MethodInvocationTree t, Void x) {
                    if (trees.getElement(getCurrentPath()) instanceof ExecutableElement m) out.add(methodId(m));
                    return super.visitMethodInvocation(t, x);
                }

                @Override
                public Void visitMemberReference(MemberReferenceTree t, Void x) {
                    if (trees.getElement(getCurrentPath()) instanceof ExecutableElement m) out.add(methodId(m));
                    return null;
                }

                @Override
                public Void visitIdentifier(IdentifierTree t, Void x) {
                    TypeMirror type = trees.getTypeMirror(getCurrentPath());
                    if (type instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te
                            && projectTypes.contains(te)) {
                        out.addAll(functionalImplementations(te));
                    }
                    return null;
                }
            }.scan(exprPath, null);
            return out;
        }

        /** For a handler object, the methods it implements from functional interfaces (e.g. RouteHandler#handle). */
        List<String> functionalImplementations(TypeElement te) {
            List<String> out = new ArrayList<>();
            for (Element member : te.getEnclosedElements()) {
                if (!(member instanceof ExecutableElement cm) || cm.getKind() != ElementKind.METHOD) continue;
                for (TypeMirror iface : allInterfaces(te.asType())) {
                    TypeElement ie = (TypeElement) ((DeclaredType) iface).asElement();
                    if (ie.getAnnotation(FunctionalInterface.class) == null) continue;
                    for (Element im : ie.getEnclosedElements()) {
                        if (im instanceof ExecutableElement iem && elements.overrides(cm, iem, te)) out.add(methodId(cm));
                    }
                }
            }
            return out;
        }

        List<TypeMirror> allInterfaces(TypeMirror t) {
            List<TypeMirror> out = new ArrayList<>();
            for (TypeMirror s : types.directSupertypes(t)) {
                if (((DeclaredType) s).asElement().getKind() == ElementKind.INTERFACE) out.add(s);
                out.addAll(allInterfaces(s));
            }
            return out;
        }

        void discoverAnnotatedEntry(MethodTree tree, ExecutableElement m, String id) {
            String cls = binaryName((TypeElement) m.getEnclosingElement());
            for (AnnotationTree at : tree.getModifiers().getAnnotations()) {
                String a = simpleName(at);
                if (SPRING_HTTP.containsKey(a)) {
                    String verb = SPRING_HTTP.get(a);
                    if (verb.equals("*")) {
                        String rm = annotationValue(at, "method");
                        verb = rm != null ? lastSegment(rm) : "ANY";
                    }
                    String sub = annotationValue(at, "value", "path");
                    String path = joinPath(classPrefixes.isEmpty() ? "" : classPrefixes.peek(), sub == null ? "" : sub);
                    addEntry("http:" + verb + " " + path, "http", verb + " " + path, file, line(tree), List.of(id));
                } else if (a.equals("Scheduled")) {
                    addEntry("scheduled:" + shortOwner(id), "scheduled", "@Scheduled " + shortOwner(id), file, line(tree), List.of(id));
                } else if (MESSAGE_LISTENERS.contains(a)) {
                    String topic = annotationValue(at, "topics", "queues", "destination", "value");
                    String label = "@" + a + (topic != null ? " " + topic : "") + " " + shortOwner(id);
                    addEntry("message:" + (topic != null ? topic : shortOwner(id)), "message", label, file, line(tree), List.of(id));
                } else if (JUNIT.contains(a)) {
                    addEntry("junit:" + cls + "#" + m.getSimpleName(), "junit",
                            cls.substring(cls.lastIndexOf('.') + 1) + "#" + m.getSimpleName(), file, line(tree), List.of(id));
                }
            }
            if (m.getSimpleName().contentEquals("main") && m.getModifiers().contains(Modifier.STATIC)
                    && m.getParameters().size() == 1 && !isTest) {
                addEntry("main:" + cls, "main", "main " + cls, file, line(tree), List.of(id));
            }
        }

        String simpleName(AnnotationTree at) {
            return lastSegment(at.getAnnotationType().toString());
        }

        /** First of the named attributes that resolves to a string (first element if it is an array). */
        String annotationValue(AnnotationTree at, String... names) {
            TreePath annPath = TreePath.getPath(cu, at);
            for (String want : names) {
                for (ExpressionTree arg : at.getArguments()) {
                    String key = "value";
                    ExpressionTree val = arg;
                    TreePath parent = annPath;
                    if (arg instanceof AssignmentTree as) {
                        key = as.getVariable().toString();
                        val = as.getExpression();
                        parent = new TreePath(annPath, as);
                    }
                    if (!key.equals(want)) continue;
                    if (val instanceof NewArrayTree na && na.getInitializers() != null && !na.getInitializers().isEmpty()) {
                        parent = new TreePath(parent, na);
                        val = na.getInitializers().get(0);
                    }
                    String s = constStringAt(val, parent);
                    if (s != null) return s;
                    if (val instanceof MemberSelectTree || val instanceof IdentifierTree) return val.toString();
                }
            }
            return null;
        }

        String constString(ExpressionTree e) {
            return constStringAt(e, getCurrentPath());
        }

        String constStringAt(ExpressionTree e, TreePath parent) {
            if (e instanceof LiteralTree l && l.getValue() instanceof String s) return s;
            Element el = trees.getElement(new TreePath(parent, e));
            if (el instanceof VariableElement ve && ve.getConstantValue() instanceof String s) return s;
            return null;
        }

        boolean isSubtypeOf(Element e, String qualified) {
            TypeElement target = elements.getTypeElement(qualified);
            return target != null && e instanceof TypeElement te
                    && types.isSubtype(types.erasure(te.asType()), types.erasure(target.asType()));
        }
    }

    static String lastSegment(String s) {
        int i = s.lastIndexOf('.');
        return i < 0 ? s : s.substring(i + 1);
    }

    static String shortOwner(String id) {
        String cls = id.substring(0, id.indexOf('#'));
        String rest = id.substring(id.indexOf('#') + 1);
        int paren = rest.indexOf('(');
        return lastSegment(cls) + "." + (paren < 0 ? rest : rest.substring(0, paren));
    }

    static String joinPath(String a, String b) {
        String s = ("/" + a + "/" + b).replaceAll("/+", "/");
        return s.length() > 1 && s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /** Minimal JSON writer for maps, lists, strings, numbers and booleans. */
    static final class Json {
        static String write(Object o) {
            StringBuilder sb = new StringBuilder();
            write(o, sb);
            return sb.toString();
        }

        static void write(Object o, StringBuilder sb) {
            if (o == null) sb.append("null");
            else if (o instanceof String s) str(s, sb);
            else if (o instanceof Number || o instanceof Boolean) sb.append(o);
            else if (o instanceof Map<?, ?> m) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    str(String.valueOf(e.getKey()), sb);
                    sb.append(':');
                    write(e.getValue(), sb);
                }
                sb.append("}\n");
            } else if (o instanceof Collection<?> c) {
                sb.append('[');
                boolean first = true;
                for (Object x : c) {
                    if (!first) sb.append(',');
                    first = false;
                    write(x, sb);
                }
                sb.append(']');
            } else str(o.toString(), sb);
        }

        static void str(String s, StringBuilder sb) {
            sb.append('"');
            for (char c : s.toCharArray()) {
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                        else sb.append(c);
                    }
                }
            }
            sb.append('"');
        }
    }
}
