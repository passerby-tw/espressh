package org.espressh.jbox;

import java.nio.file.Path;
import java.util.Arrays;
import org.espressh.api.JvkSystem;

/** Minimal JBox dispatcher. Runs in Guest (legacy) or HostRuntime (boot-time opt-in). */
public final class JBox {
    private JBox() {}
    public static void main(String[] args) throws Exception {
        if(args.length==0)throw new IllegalArgumentException("Missing target");
        if(args[0].equals("esh")) {Esh.main(Arrays.copyOfRange(args,1,args.length));return;}
        if(args[0].equals("init")) {Init.main(Arrays.copyOfRange(args,1,args.length));return;}
        if(args[0].equals("shutdown")) {
            JvkSystem.current().requestShutdown();return;
        }
        int code=runApplet(args);
        if(code!=0)System.exit(code);
    }
    /** Trusted HostRuntime entry. Never calls System.exit or mutates JVM globals. */
    public static int runHost(String[] args, JBoxContext ctx) throws Exception {
        if(args.length==0)throw new IllegalArgumentException("Missing target");
        try(var scope=CommandScope.enter()) {
            try {
                scope.checkCancelled();
                if(args[0].equals("esh")) {
                    Esh.run(Arrays.copyOfRange(args,1,args.length), ctx);
                    return scope.complete(0);
                }
                if(args[0].equals("init")) {
                    Init.run(Arrays.copyOfRange(args,1,args.length), ctx);
                    return scope.complete(0);
                }
                if(args[0].equals("shutdown")) {
                    ctx.sys().requestShutdown();
                    return scope.complete(0);
                }
                return scope.complete(dispatch(ctx, args));
            } catch(CommandScope.Interrupted interrupted) {
                return scope.complete(130);
            }
        }
    }
    public static int runApplet(String[] args) {
        return runApplet(Path.of(System.getProperty("user.dir")),args);
    }
    /** Per-command directory is data, never a mutation of JVM-wide properties. */
    public static int runAppletAt(String[] invocation) {
        if(invocation.length<2)throw new IllegalArgumentException("Missing command directory or applet");
        return runApplet(Path.of(invocation[0]),Arrays.copyOfRange(invocation,1,invocation.length));
    }
    /** Optional runtime dispatcher protocol; these hooks never create or stop a JVP. */
    public static void beginApplet(long generation) { CommandScope.begin(generation); }
    public static boolean interruptApplet(long generation) { return CommandScope.interrupt(generation); }
    public static void endApplet(long generation) { CommandScope.end(generation); }
    private static int runApplet(Path cwd,String[] args) {
        JBoxContext ctx = JBoxContext.forApplet(cwd, System.in, System.out, System.err);
        try(var scope=CommandScope.enter()) {
            try {
                scope.checkCancelled();
                return scope.complete(dispatch(ctx,args));
            } catch(CommandScope.Interrupted interrupted) {
                return scope.complete(130);
            }
        }
    }
    private static int dispatch(JBoxContext ctx,String[] args) {
        if(args.length==0) throw new IllegalArgumentException("Missing applet");
        switch(args[0]) {
            case "true": return 0;
            case "false": return 1;
            case "echo":
                ctx.out().println(String.join(" ",Arrays.copyOfRange(args,1,args.length)));
                ctx.out().flush();
                return 0;
            case "pwd":
                if(args.length!=1) {ctx.err().println("pwd: unsupported arguments");ctx.err().flush();return 2;}
                ctx.out().println(ctx.cwd());ctx.out().flush();return 0;
            case "cat": return Cat.run(ctx.cwd(),Arrays.copyOfRange(args,1,args.length),ctx.in(),ctx.out(),ctx.err());
            case "ls": return Listing.run(ctx.cwd(),Arrays.copyOfRange(args,1,args.length),ctx.out(),ctx.err());
            case "ps": case "top": return ProcessView.run(args,ctx.sys(),ctx.in(),ctx.out(),ctx.err());
            default: throw new IllegalArgumentException("ENTRY_NOT_FOUND: "+args[0]);
        }
    }
}
