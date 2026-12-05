package org.espressh.bootstrap;

import com.oracle.truffle.espresso.polyglot.Interop;
import com.oracle.truffle.espresso.polyglot.Polyglot;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/** TruffleIO carries standard-stream bytes; the Host bridge supplies explicit flush only. */
public final class IoBootstrap {
    public static void install() {
        Object out=Polyglot.importObject("process_stdout");
        Object err=Polyglot.importObject("process_stderr");
        // Keep shell reads unbuffered and use generic InputStream convenience
        // methods instead of FileInputStream's regular-file native fast paths.
        // Generic available()==0 and close() preserve the old borrowed-stream semantics.
        var input=new FileInputStream(FileDescriptor.in);
        var guestIn=new InputStream(){
            @Override public int read() throws IOException { return input.read(); }
            @Override public int read(byte[] bytes,int offset,int length) throws IOException {
                return input.read(bytes,offset,length);
            }
            // InputStream.close() leaves the borrowed descriptor open.
        };
        OutputStream guestOut=output(FileDescriptor.out,out);
        OutputStream guestErr=output(FileDescriptor.err,err);
        System.setIn(guestIn);
        System.setOut(new PrintStream(guestOut,true,StandardCharsets.UTF_8));
        System.setErr(new PrintStream(guestErr,true,StandardCharsets.UTF_8));
    }

    private static OutputStream output(FileDescriptor descriptor,Object endpoint) {
        // EspressoLibs implements FileOutputStream.writeBytes. Use that entry for
        // single-byte writes too; its default flush does not reach Host buffers.
        return new FileOutputStream(descriptor){
            @Override public void write(int value) throws IOException {
                super.write(new byte[]{(byte)value},0,1);
            }
            @Override public void flush() throws IOException {
                try {
                    Interop.invokeMember(endpoint,"flush");
                } catch (Throwable failure) {
                    // Reflection previously wrapped any failure thrown by the call.
                    throw new IOException(failure);
                }
            }
            @Override public void close() { }
        };
    }
}
