package org.espressh.jbox;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.espressh.api.JvkSystem;

/** Managed shell: parsing and shell-local state stay here; execution goes through sys. */
public final class Esh {
    private Esh() {}
    public static void main(String[] args) throws Exception {
        run(args, JBoxContext.guest());
    }
    static void run(String[] args, JBoxContext ctx) throws Exception {
        var sys=ctx.sys();
        var out=ctx.out();
        var err=ctx.err();
        var home=Path.of(ctx.env().getOrDefault("HOME",System.getProperty("user.home")));
        var state=new ShellState(ctx.cwd(),home,ctx.env(),ctx.classpath(),ctx.runtimeId());
        boolean nested=!rootTerminal(sys);
        if(!nested){systemConfig("profile",state);userConfig("esh_profile",state);}
        systemConfig("eshrc",state);userConfig(".eshrc",state);
        var resolver=new CommandResolver();
        var input=new ShellInput(ctx.in());
        prompt: while(true) {
            String text;
            if(ctx.lineInput()!=null) {
                String read=ctx.lineInput().readLine("esh> ");
                if(read==null)return;
                if(read.equals("\u0003"))continue;
                text=read.trim();
            } else {
                out.print("esh> ");out.flush();
                ByteArrayOutputStream line=new ByteArrayOutputStream();int value;
                while((value=input.read())!=-1&&value!='\n'&&value!='\r') {
                    if(value==3){line.reset();out.println();out.flush();continue prompt;}
                    ShellInput.append(line,value);
                }
                if(value==-1)return; // Transport EOF does not define a keyboard exit binding.
                text=line.toString(StandardCharsets.UTF_8).trim();
            }
            if(text.isEmpty())continue;
            try {
                var command=resolver.resolve(text,state);
                if(command.launch()==null) {
                    if(command.builtin().isEmpty())continue;
                    if(command.builtin().equals("exit")) {
                        if(!rootTerminal(sys) || sys.tryCloseTerminal())return;
                        if(confirmShutdown(ctx,input,out)){sys.requestShutdown();return;}
                    } else if(command.builtin().equals("kill")) {
                        var words=command.words();
                        long pid;
                        try {
                            if(words.size()!=2 || !words.get(1).matches("[0-9]+"))throw new NumberFormatException();
                            pid=Long.parseLong(words.get(1));
                            if(pid<=0)throw new NumberFormatException();
                        } catch(NumberFormatException invalid) {
                            throw new ShellException(ShellException.CONFIG_ERROR,"CONFIG_ERROR: Usage: kill <positive PID>; signals such as -9 are not supported");
                        }
                        boolean accepted=sys.kill(pid);
                        out.println("kill: "+pid+(accepted?" stop request accepted":" process already ended"));
                        out.flush();
                    } else if(List.of("cd","set","export","alias").contains(command.builtin())) {
                        state.configure(text);
                        if((command.builtin().equals("set") && command.words().size()==1)
                           || (command.builtin().equals("export") && (command.words().size()==1
                               || command.words().size()==2 && command.words().get(1).equals("-p")))) {
                            out.print(state.displayVariables(command.builtin().equals("export")));
                            out.flush();
                        }
                    }
                    else if(command.builtin().equals("runat --list")) RuntimeView.display(sys.runtimeList(),state.runtimeId(),out);
                    else throw new ShellException(ShellException.COMMAND_NOT_AVAILABLE,"Command not connected: "+text);
                } else {
                    var request=command.launch();
                    if(ctx.hostMode() && command.explicitRuntime() && command.isLifecycleTarget()) {
                        throw new ShellException(
                            ShellException.CONFIG_ERROR,
                            "CONFIG_ERROR: Explicit runat is not supported for lifecycle target in HostRuntime mode");
                    }
                    else if(command.background())sys.spawn(request);
                    else if(ctx.hostMode() && command.usesHostApplet()) {
                        int code=sys.runApplet(request);
                        if(code!=0 && code!=130) {
                            // Error details are already written to stderr by the applet.
                        }
                    }
                    else if(!ctx.hostMode() && command.usesAppletWorker())sys.runApplet(request);
                    else {
                        long pid=sys.spawn(request);
                        var result=sys.waitOutcome(pid);
                        if(result.state().equals("FAILED")) {
                            String error=result.error();
                            String message=result.message();
                            err.println("COMMAND_FAILED: "+error+(message.isBlank()?"":": "+message));
                            err.flush();
                        }
                    }
                }
            } catch(Exception failure) {
                Throwable cause=failure;while(cause.getCause()!=null)cause=cause.getCause();
                if(String.valueOf(cause.getMessage()).contains("SOURCE_CLOSED: caller stopped"))return;
                err.println("COMMAND_FAILED: "+cause.getMessage());err.flush();
            }
        }
    }
    private static void systemConfig(String name,ShellState state) throws IOException {
        String logicalName="/etc/"+name;
        String source="META-INF"+logicalName;
        try(InputStream resource=Esh.class.getClassLoader().getResourceAsStream(source)) {
            if(resource!=null)StartupFiles.execute(source,
                new String(resource.readAllBytes(),StandardCharsets.UTF_8),state::configure);
        } catch(IOException failure) {
            throw new ShellException(ShellException.CONFIG_ERROR,source+": Cannot read configuration",failure);
        }
    }
    private static void userConfig(String name,ShellState state) throws IOException {
        Path path=state.home().resolve(name);String text;
        try { text=Files.readString(path); }
        catch(NoSuchFileException missing) { return; }
        catch(IOException failure) {
            throw new ShellException(ShellException.CONFIG_ERROR,path+": Cannot read configuration",failure);
        }
        StartupFiles.execute(path.toString(),text,state::configure);
    }
    private static boolean rootTerminal(JvkSystem sys) {
        return sys.terminalState().root();
    }
    private static boolean confirmShutdown(JBoxContext ctx, ShellInput input, PrintStream out)throws IOException {
        while(true){
            String answer;
            if(ctx.lineInput()!=null) {
                String read=ctx.lineInput().readLine("Shut down Espressh and stop all running programs? [Y/n] ");
                if(read==null)throw new EOFException("Frontend transport lost during exit confirmation");
                if(read.equals("\u0003"))return false;
                answer=read.trim();
            } else {
                out.print("Shut down Espressh and stop all running programs? [Y/n] ");out.flush();
                ByteArrayOutputStream reply=new ByteArrayOutputStream();int value;
                while((value=input.read())!=-1&&value!='\n'&&value!='\r'){
                    if(value==3){out.println();out.flush();return false;}
                    ShellInput.append(reply,value);
                }
                if(value==-1)throw new EOFException("Frontend transport lost during exit confirmation");
                answer=reply.toString(StandardCharsets.UTF_8).trim();
            }
            if(answer.isEmpty()||answer.equalsIgnoreCase("y"))return true;
            if(answer.equalsIgnoreCase("n"))return false;
        }
    }
}
