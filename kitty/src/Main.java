import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

public class Main {

    // max payload size per chunk in the kitty graphics protocol 
    private static final int CHUNK_SIZE = 4096;

    public static void main(String[] args) throws Exception {

        byte[] pngBytes = Files.readAllBytes(Path.of("sample.png"));
        String base64 = Base64.getEncoder().encodeToString(pngBytes);

        StringBuilder sb = new StringBuilder();
        for (int offset = 0; offset < base64.length(); offset += CHUNK_SIZE) {

            int end = Math.min(offset + CHUNK_SIZE, base64.length());
            String chunk = base64.substring(offset, end);

            // m=1 / m=0
            int more = (end == base64.length()) ? 0 : 1;

            // ESC _ G (0x1B 0x5F 0x47)
            sb.append("\u001B_G");

            if (offset == 0) {
                // a=T : Transmit and display
                // f=100 : PNG
                sb.append("a=T,f=100,");
            }
            sb.append("m=").append(more);
            sb.append(';');
            sb.append(chunk);

            // String Terminator: ESC \ (0x1B 0x5C)
            sb.append("\u001B\\");
        }

        System.out.println("== kitty ==========");
        System.out.print(sb.toString());
        System.out.println();
        System.out.flush();
    }

}
