package dev.rsl.sim;

import com.google.gson.*;
import java.io.*;
import java.util.List;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A single ordered pipe. Only the trusted launcher supplies the command. */
final class CircuitWorker implements AutoCloseable {
    private final Process process;
    private final BufferedWriter send;
    private final BlockingQueue<Object> replies = new LinkedBlockingQueue<>();
    private final CircuitPreview.Meter meter;

    CircuitWorker(List<String> command, CircuitPreview.Meter meter) throws IOException {
        this.meter=meter;
        process=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        send=process.outputWriter(UTF_8);
        Thread.startVirtualThread(()->{
            try(var input=process.inputReader(UTF_8)) {
                for(String line; (line=input.readLine())!=null;) replies.add(line);
                replies.add(new EOFException("电路预检进程提前关闭"));
            } catch(IOException e) { replies.add(e); }
        });
    }

    JsonObject exchange(JsonObject request) throws IOException {
        send.write(request.toString());
        send.newLine();
        send.flush();
        try {
            for(;;) {
                var answer=replies.poll(100,TimeUnit.MILLISECONDS);
                if(answer==null) { meter.checkpoint(); continue; }
                if(answer instanceof IOException e)throw e;
                JsonElement data=JsonParser.parseString((String)answer);
                if(!data.isJsonObject())throw new IOException("电路预检进程未返回对象");
                return data.getAsJsonObject();
            }
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("电路预检被中断");
        } catch(JsonParseException malformed) {
            throw new IOException("电路预检进程响应格式不正确",malformed);
        }
    }

    void finish() throws IOException {
        send.close();
        try {
            while(!process.waitFor(100,TimeUnit.MILLISECONDS))meter.checkpoint();
            if(process.exitValue()!=0)throw new IOException("电路预检进程退出码 "+process.exitValue());
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("电路预检被中断");
        }
    }
    @Override public void close() {
        if(process.isAlive())process.destroyForcibly();
        try { send.close(); } catch(IOException ignored) { }
    }
}
