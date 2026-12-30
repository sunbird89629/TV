package com.fongmi.aiagent;

import com.fongmi.aiagent.AiAgentHost.*;
import com.google.gson.*;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class ModelFlowTest {
    @Test public void oneRoundWithLocalModel() throws Exception {
        String query = "找一部悬疑片，必须90分钟以内";
        List<String> searches = new CopyOnWriteArrayList<>();
        BlockingQueue<Finder.State> end = new LinkedBlockingQueue<>();
        Finder finder = new Finder(new AiAgentHost() {
            public boolean current() { return true; }
            public List<Site> getSearchableSites() { return List.of(new Site("private-id","来源")); }
            public List<Film> search(Site site, String title) {
                searches.add(title);
                return List.of(new Film("1",title,"2024","悬疑","","",""));
            }
            public Film getDetail(Site site,String id) {
                return new Film(id,"夜航","2024","悬疑","片长：89分钟","","");
            }
        }, state -> { if(state.done()) end.add(state); });
        try (ServerSocket server = new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(4000);
            finder.start("http://127.0.0.1:"+server.getLocalPort()+"/v1","fake","demo",query);
            try (Socket socket=server.accept()) {
                socket.setSoTimeout(4000);
                DataInputStream input=new DataInputStream(socket.getInputStream());
                assertEquals("POST /v1/chat/completions HTTP/1.1",input.readLine());
                int size=0;
                for (String line; !(line=input.readLine()).isEmpty();)
                    if(line.startsWith("Content-Length: ")) size=Integer.parseInt(line.substring(16));
                byte[] data=new byte[size];
                input.readFully(data);
                String request=new String(data,StandardCharsets.UTF_8);
                assertTrue(request.contains(query));
                assertFalse(request.contains("private-id"));
                String reply="{\"films\":[{\"title\":\"夜航\",\"year\":\"2024\"}],\"hard\":[]}";
                byte[] body=("{\"choices\":[{\"message\":{\"content\":"+new Gson().toJson(reply)+"}}]}").getBytes(StandardCharsets.UTF_8);
                socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: "+body.length+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(body);
            }
            Finder.State result=end.poll(4,TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals(List.of("夜航"),searches);
            assertEquals(0,result.hits().get(0).group());
        } finally { finder.cancel(); }
    }
}
