import com.sun.jdi.*;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.LaunchingConnector;
import com.sun.jdi.event.*;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Runs JUnit tests under the JDK debugger interface and records every project method actually entered,
 * as a call tree per thread (project frames only; library frames in between are skipped).
 * No agent, no bytecode rewriting, no code changes in the project.
 *
 * Usage: java RuntimeTracer.java <classpathFile> <outDir> <packagePrefix> <Class#method | Class>...
 * Each selector runs in its own JVM and writes <outDir>/<Class#method>.json.
 */
public class RuntimeTracer {

    static final int MAX_NODES = 150_000;

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("usage: java RuntimeTracer.java <classpathFile> <outDir> <packagePrefix> <selector>...");
            System.exit(2);
        }
        String cp = Files.readString(Path.of(args[0])).trim();
        Path outDir = Path.of(args[1]);
        String prefix = args[2];
        Files.createDirectories(outDir);
        for (int i = 3; i < args.length; i++) {
            trace(cp, outDir, prefix, args[i]);
        }
    }

    static final class Frame {
        final String method;
        final int line;
        int count = 0;
        final List<Frame> children = new ArrayList<>();

        Frame(String method, int line) {
            this.method = method;
            this.line = line;
        }
    }

    static final class ThreadTrace {
        final String name;
        final List<Frame> roots = new ArrayList<>();

        ThreadTrace(String name) {
            this.name = name;
        }
    }

    static void trace(String cp, Path outDir, String prefix, String selector) throws Exception {
        String select = selector.contains("#") ? "--select-method " + selector : "--select-class " + selector;
        LaunchingConnector connector = Bootstrap.virtualMachineManager().defaultConnector();
        Map<String, Connector.Argument> cargs = connector.defaultArguments();
        cargs.get("main").setValue("org.junit.platform.console.ConsoleLauncher execute --disable-banner "
                + "--details=summary --disable-ansi-colors " + select);
        cargs.get("options").setValue("-cp " + cp);
        long started = System.currentTimeMillis();
        VirtualMachine vm = connector.launch(cargs);

        List<String> output = Collections.synchronizedList(new ArrayList<>());
        drain(vm.process().getInputStream(), output);
        drain(vm.process().getErrorStream(), output);

        // Method entry/exit events would force the whole JVM into the interpreter; a breakpoint on the
        // first instruction of each project method only slows those methods down.
        EventRequestManager erm = vm.eventRequestManager();
        ClassPrepareRequest prepare = erm.createClassPrepareRequest();
        prepare.addClassFilter(prefix + "*");
        prepare.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        prepare.enable();

        Map<Long, ThreadTrace> threads = new LinkedHashMap<>();
        Map<String, Integer> executed = new TreeMap<>();
        Map<Method, String> ids = new HashMap<>();
        int[] nodeCount = {0};
        boolean done = false;
        while (!done) {
            EventSet set = vm.eventQueue().remove();
            for (Event ev : set) {
                if (ev instanceof ClassPrepareEvent prepared) {
                    for (Method m : prepared.referenceType().methods()) {
                        if (m.isAbstract() || m.isNative() || methodId(m) == null) continue;
                        Location loc = m.location();
                        if (loc == null) continue;
                        BreakpointRequest bp = erm.createBreakpointRequest(loc);
                        bp.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                        bp.enable();
                    }
                } else if (ev instanceof BreakpointEvent be) {
                    ThreadReference thread = be.thread();
                    List<StackFrame> frames;
                    try {
                        frames = thread.frames();
                    } catch (IncompatibleThreadStateException e) {
                        continue;
                    }
                    List<String[]> path = new ArrayList<>();
                    for (int i = frames.size() - 1; i >= 0; i--) {
                        Location loc = frames.get(i).location();
                        Method m = loc.method();
                        if (!m.declaringType().name().startsWith(prefix)) continue;
                        String id = ids.computeIfAbsent(m, RuntimeTracer::methodId);
                        if (id != null) path.add(new String[]{id, String.valueOf(loc.lineNumber())});
                    }
                    if (path.isEmpty()) continue;
                    executed.merge(path.get(path.size() - 1)[0], 1, Integer::sum);
                    ThreadTrace tt = threads.computeIfAbsent(thread.uniqueID(), k -> new ThreadTrace(safeName(thread)));
                    insert(tt, path, nodeCount);
                } else if (ev instanceof VMDeathEvent || ev instanceof VMDisconnectEvent) {
                    done = true;
                }
            }
            if (!done) {
                try {
                    set.resume();
                } catch (VMDisconnectedException e) {
                    done = true;
                }
            }
        }
        int exitCode = vm.process().waitFor();
        Thread.sleep(200);

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("selector", selector);
        doc.put("exitCode", exitCode);
        doc.put("passed", exitCode == 0);
        doc.put("millis", System.currentTimeMillis() - started);
        doc.put("truncated", nodeCount[0] >= MAX_NODES);
        doc.put("executed", executed);
        List<Object> threadDocs = new ArrayList<>();
        for (ThreadTrace tt : threads.values()) {
            if (tt.roots.isEmpty()) continue;
            Map<String, Object> td = new LinkedHashMap<>();
            td.put("thread", tt.name);
            td.put("calls", tt.roots.stream().map(RuntimeTracer::frameDoc).toList());
            threadDocs.add(td);
        }
        doc.put("threads", threadDocs);
        List<String> tail;
        synchronized (output) {
            tail = new ArrayList<>(output.subList(Math.max(0, output.size() - 60), output.size()));
        }
        doc.put("output", tail);
        Path out = outDir.resolve(selector.replaceAll("[^A-Za-z0-9_.#-]", "_") + ".json");
        Files.writeString(out, Json.write(doc), StandardCharsets.UTF_8);
        System.out.printf("runtime: %s %s, %d distinct methods, %d threads -> %s%n",
                selector, exitCode == 0 ? "PASSED" : "FAILED(exit " + exitCode + ")", executed.size(), threadDocs.size(), out);
    }

    /**
     * Adds one call (the stack of project frames at a method's first instruction) to the thread's tree.
     * A node's line is where its caller was when it made the call; its count is how many times that
     * exact path was entered.
     */
    static void insert(ThreadTrace tt, List<String[]> path, int[] nodeCount) {
        List<Frame> level = tt.roots;
        int callerLine = 0;
        for (int i = 0; i < path.size(); i++) {
            String id = path.get(i)[0];
            Frame found = null;
            for (Frame f : level) {
                if (f.method.equals(id)) {
                    found = f;
                    break;
                }
            }
            if (found == null) {
                if (nodeCount[0] >= MAX_NODES) return;
                nodeCount[0]++;
                found = new Frame(id, callerLine);
                level.add(found);
            }
            if (i == path.size() - 1) found.count++;
            callerLine = Integer.parseInt(path.get(i)[1]);
            level = found.children;
        }
    }

    /**
     * Same id shape as StaticCallGraph: binary.Class#name(SimpleParam,...); null for synthetic plumbing.
     * Lambda bodies become Class#lambda$enclosing$N@L<first line>, which trace.py maps to the static lambda.
     */
    static String methodId(Method m) {
        String name = m.name();
        String cls = m.declaringType().name();
        if (cls.contains("$$Lambda") || m.isBridge()) return null;
        if (name.startsWith("lambda$")) {
            Location loc = m.location();
            return cls + "#" + name + "@L" + (loc == null ? 0 : loc.lineNumber());
        }
        if (m.isSynthetic()) return null;
        if (name.equals("<clinit>")) return cls + "#<fields>()";
        StringJoiner params = new StringJoiner(",", "(", ")");
        for (String t : m.argumentTypeNames()) {
            String simple = t.substring(t.lastIndexOf('.') + 1);
            params.add(simple.substring(simple.lastIndexOf('$') + 1));
        }
        return m.declaringType().name() + "#" + name + params;
    }

    static Map<String, Object> frameDoc(Frame f) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("m", f.method);
        d.put("line", f.line);
        if (f.count != 1) d.put("n", f.count);
        if (!f.children.isEmpty()) d.put("c", f.children.stream().map(RuntimeTracer::frameDoc).toList());
        return d;
    }

    static String safeName(ThreadReference t) {
        try {
            return t.name();
        } catch (Exception e) {
            return "thread-" + t.uniqueID();
        }
    }

    static void drain(InputStream in, List<String> sink) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sink.add(line);
                    if (sink.size() > 2000) sink.remove(0);
                }
            } catch (Exception ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
    }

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
                sb.append('}');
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
