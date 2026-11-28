package lanchat;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;

/** Console output shared by all threads: one line at a time, never interleaved. */
final class Ui {
    private final PrintStream out;

    Ui() {
        try {
            out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    synchronized void println(String line) {
        out.println(line);
        out.flush();
    }
}
