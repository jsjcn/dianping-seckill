package com.hmdp.support.config;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import java.net.URI;
import java.nio.file.Path;
import java.util.Set;

/** Runs before application singletons, including Flyway and remote adapters. Never echoes values. */
@Configuration(proxyBeanMethods=false)
@Profile("prod")
public class ProductionConfiguration {
    @Bean static BeanFactoryPostProcessor productionConfigurationGuard(Environment env) {
        validate(env); return ignored -> {};
    }
    static void validate(Environment env) {
        String database=required(env,"spring.datasource.url",1);
        require(database.startsWith("jdbc:mysql://"),"spring.datasource.url must use a dedicated MySQL database");
        URI db=uri(database.substring(5),"spring.datasource.url");
        require(db.getHost()!=null && db.getUserInfo()==null && db.getPath()!=null && db.getPath().matches("/[A-Za-z0-9_]+"),"spring.datasource.url has an invalid database address");
        require(!Set.of("/mysql","/sys","/performance_schema","/information_schema").contains(db.getPath()),"spring.datasource.url must name an application database");
        String query=db.getRawQuery()==null?"":db.getRawQuery();
        require(!query.matches("(?is).*(^|&)(user|password)=.*"),"Database credentials must use separate properties");
        require(loopback(db.getHost()) || query.matches("(?is)(.*&)?sslMode=VERIFY_IDENTITY(&.*)?"),"Remote MySQL requires sslMode=VERIFY_IDENTITY");
        String username=required(env,"spring.datasource.username",1);
        require(!username.equalsIgnoreCase("root"),"Production database account must not be root");
        required(env,"spring.datasource.password",1);
        required(env,"support.business-token",32); required(env,"support.internal-token",32); required(env,"support.deepseek-key",20);
        endpoint(required(env,"support.business-url",1),"support.business-url");
        endpoint(required(env,"support.embedding-url",1),"support.embedding-url");
        String index=required(env,"support.index-path",1);
        try { require(Path.of(index).isAbsolute(),"support.index-path must be an absolute persistent directory"); }
        catch(java.nio.file.InvalidPathException invalid) { throw new IllegalStateException("support.index-path is invalid"); }
        require(!env.getProperty("support.demo",Boolean.class,false),"support.demo must be false in production");
    }
    private static String required(Environment env,String name,int min) {
        String value=env.getProperty(name); require(value!=null && !value.isBlank() && value.length()>=min,"Missing or insufficient production configuration: "+name); return value;
    }
    private static URI uri(String value,String name) {
        try { return URI.create(value); } catch(IllegalArgumentException invalid) { throw new IllegalStateException("Invalid endpoint configuration: "+name); }
    }
    private static void endpoint(String value,String name) {
        URI endpoint=uri(value,name);
        require(endpoint.getHost()!=null && endpoint.getUserInfo()==null && endpoint.getQuery()==null && endpoint.getFragment()==null
            && (endpoint.getPath().isEmpty() || endpoint.getPath().equals("/"))
            && ("https".equals(endpoint.getScheme()) || ("http".equals(endpoint.getScheme()) && loopback(endpoint.getHost()))),
            name+" requires HTTPS or loopback HTTP, without credentials, path or query");
    }
    private static boolean loopback(String host) { return Set.of("127.0.0.1","localhost","[::1]","::1").contains(host); }
    private static void require(boolean condition,String message) { if(!condition) throw new IllegalStateException(message); }
}
