package com.enonic.kubernetes.operator.ingress;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.networking.v1.IngressBuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OperatorXp8ConfigSyncTest
{
    private static final String P = "enonic.cloud/xp8.vhost.mapping.1.";

    @Test
    void webMapping()
    {
        Mapping m = single( Map.of( P + "host", "env.example.com", P + "source", "/", P + "target", "/admin",
                                    P + "idProvider", "enonic-cloud=default\nsystem=enabled" ) );

        assertEquals( 8080, m.port() );
        assertTrue( m.appliesTo( "/", 8080 ) );
        assertFalse( m.appliesTo( "/other", 8080 ) );
        assertFalse( m.appliesTo( "/", 4848 ) );
        assertFalse( m.appliesTo( "/", null ) );
        assertEquals( """


                          mapping.admin-1.host=env.example.com
                          mapping.admin-1.source=/
                          mapping.admin-1.target=/admin
                          mapping.admin-1.idProvider.enonic-cloud=default
                          mapping.admin-1.idProvider.system=enabled""", render( m ) );
    }

    @Test
    void managementMapping()
    {
        Mapping m = single( Map.of( P + "host", "env-mgmt.example.com", P + "source", "/", P + "target", "/",
                                    P + "idProvider", "enonic-cloud=enabled\nenonic-cloud.flows=autologin,k8s", P + "endpoint", "management",
                                    P + "allow", "role:system.admin" ) );

        assertEquals( 4848, m.port() );
        assertTrue( m.appliesTo( "/server:app/", 4848 ) );
        assertTrue( m.appliesTo( "/server:project/", 4848 ) );
        assertFalse( m.appliesTo( "/server:app/", 8080 ) );
        assertEquals( """


                          mapping.admin-1.host=env-mgmt.example.com
                          mapping.admin-1.source=/
                          mapping.admin-1.target=/
                          mapping.admin-1.endpoint=management
                          mapping.admin-1.idProvider.enonic-cloud=enabled
                          mapping.admin-1.idProvider.enonic-cloud.flows=autologin,k8s
                          mapping.admin-1.allow=role:system.admin""", render( m ) );
    }

    @Test
    void managementMappingWithAuthorizationServer()
    {
        Mapping m = single( Map.of( P + "host", "env-mgmt.example.com", P + "source", "/", P + "target", "/",
                                    P + "idProvider", """
                                        enonic-cloud=enabled
                                        enonic-cloud.flows=autologin
                                        enonic-cloud.authorizationServer=https://env.example.com/_/idprovider/enonic-cloud
                                        """, P + "endpoint", "management" ) );

        assertEquals( """


                          mapping.admin-1.host=env-mgmt.example.com
                          mapping.admin-1.source=/
                          mapping.admin-1.target=/
                          mapping.admin-1.endpoint=management
                          mapping.admin-1.idProvider.enonic-cloud=enabled
                          mapping.admin-1.idProvider.enonic-cloud.flows=autologin
                          mapping.admin-1.idProvider.enonic-cloud.authorizationServer=https://env.example.com/_/idprovider/enonic-cloud""",
                      render( m ) );
    }

    @Test
    void webMappingWithIssuesFor()
    {
        Mapping m = single( Map.of( P + "host", "env.example.com", P + "source", "/", P + "target", "/admin", P + "idProvider", """
            enonic-cloud=default
            enonic-cloud.flows=login,logout,device,code,register
            enonic-cloud.issuesFor=https://env-mgmt.example.com
            """ ) );

        assertEquals( """


                          mapping.admin-1.host=env.example.com
                          mapping.admin-1.source=/
                          mapping.admin-1.target=/admin
                          mapping.admin-1.idProvider.enonic-cloud=default
                          mapping.admin-1.idProvider.enonic-cloud.flows=login,logout,device,code,register
                          mapping.admin-1.idProvider.enonic-cloud.issuesFor=https://env-mgmt.example.com""", render( m ) );
    }

    @Test
    void managementMappingWithContext()
    {
        Mapping m = single( Map.of( P + "host", "env-mgmt.example.com", P + "source", "/", P + "target", "/", P + "endpoint", "management",
                                    P + "context", """
                                        api.rest.enabled=false

                                        api.server:index.verbs = get,reindex
                                        """ ) );

        assertEquals( """


                          mapping.admin-1.host=env-mgmt.example.com
                          mapping.admin-1.source=/
                          mapping.admin-1.target=/
                          mapping.admin-1.endpoint=management
                          mapping.admin-1.context.api.rest.enabled=false
                          mapping.admin-1.context.api.server\\:index.verbs=get,reindex""", render( m ) );
    }

    @Test
    void noLocalhostMappingByDefault()
    {
        assertEquals( "enabled = true", OperatorXp8ConfigSync.createVHostData( List.of(), List.of( "main" ) ) );
    }

    @Test
    void localhostMappingWhenConfigured()
    {
        assertEquals( """
                          enabled = true

                          mapping.localhost.host = localhost
                          mapping.localhost.source = /
                          mapping.localhost.target = /
                          mapping.localhost.idProvider.system = default""", OperatorXp8ConfigSync.vhostDefaults( true ) );
        assertEquals( "enabled = true", OperatorXp8ConfigSync.vhostDefaults( false ) );
    }

    @Test
    void unknownEndpointHasNoPort()
    {
        Mapping m = single( Map.of( P + "source", "/", P + "target", "/", P + "endpoint", "statistics" ) );

        assertEquals( -1, m.port() );
        assertFalse( m.appliesTo( "/", 4848 ) );
        assertFalse( m.appliesTo( "/", 8080 ) );
    }

    private static Mapping single( final Map<String, String> annotations )
    {
        Ingress ingress = new IngressBuilder().withNewMetadata().withName( "admin" ).withAnnotations( annotations ).endMetadata().build();
        Set<Mapping> mappings = OperatorXp8ConfigSync.getAnnotationMappings( ingress );
        assertEquals( 1, mappings.size() );
        return mappings.iterator().next();
    }

    private static String render( final Mapping m )
    {
        StringBuilder sb = new StringBuilder();
        OperatorXp8ConfigSync.addVHostMappings( sb, m );
        return sb.toString();
    }
}
