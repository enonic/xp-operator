package com.enonic.kubernetes.operator.ingress;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.KubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.networking.v1.IngressBuilder;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;

import com.enonic.kubernetes.crd.v1.Xp8Config;
import com.enonic.kubernetes.crd.v1.Xp8ConfigSpec;
import com.enonic.kubernetes.crd.v1.Xp8ConfigStatus;
import com.enonic.kubernetes.kubernetes.Clients;
import com.enonic.kubernetes.kubernetes.Searchers;
import com.enonic.kubernetes.operator.api.TestInformerSearcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VhostLoadedTest
{
    private static final String VHOST_FILE = "com.enonic.xp.web.vhost.cfg";

    private final TestInformerSearcher<Ingress> ingresses = new TestInformerSearcher<>();

    private final TestInformerSearcher<Xp8Config> configs = new TestInformerSearcher<>();

    private final TestInformerSearcher<ConfigMap> configMaps = new TestInformerSearcher<>();

    private final OperatorXp8ConfigSync sync = new OperatorXp8ConfigSync();

    private final OperatorIngressLabel label = new OperatorIngressLabel();

    @BeforeEach
    void setUp()
    {
        final Searchers searchers = new Searchers( configMaps, ingresses, null, null, configs, null, null );
        sync.searchers = searchers;
        sync.clients = mock( Clients.class );
        label.searchers = searchers;
        label.operatorXp8ConfigSync = sync;
        ingresses.add( adminIngress() );
    }

    @Test
    void aNewVhostConfigGetsTheMappingsOfExistingIngresses()
    {
        final Xp8Config config = vhostConfig( "", null );
        configs.add( config );
        final Resource<Xp8Config> resource = editable( config );

        sync.onNewAdd( config );

        final ArgumentCaptor<Xp8Config> replaced = ArgumentCaptor.forClass( Xp8Config.class );
        verify( resource ).replace( replaced.capture() );
        assertTrue( replaced.getValue().getSpec().getData().contains( "mapping.admin-1.host=env.example.com" ) );
    }

    @Test
    void aNewConfigOfAnotherFileIsNotSynced()
    {
        final Xp8Config config = vhostConfig( "", null );
        config.getSpec().setFile( "com.enonic.xp.app.main.cfg" );

        sync.onNewAdd( config );

        verifyNoInteractions( sync.clients );
    }

    @Test
    void aLoadedConfigWithTheMappingsInItsConfigMapIsLoaded()
    {
        final Xp8Config config = vhostConfig( null, Xp8ConfigStatus.State.READY );
        config.getSpec().setData( sync.expectedData( config ) );
        configMaps.add( configMap( "main", config.getSpec().getData() ) );

        assertEquals( Xp8ConfigStatus.State.READY, label.loadedState( config ) );
    }

    // XP loaded the config before the ingress's mappings were synced into it.
    @Test
    void aLoadedConfigWithoutTheMappingsIsNot()
    {
        final Xp8Config config = vhostConfig( "enabled = true", Xp8ConfigStatus.State.READY );
        configMaps.add( configMap( "main", "enabled = true" ) );

        assertEquals( Xp8ConfigStatus.State.PENDING, label.loadedState( config ) );
    }

    // The mappings are synced into the config, but not yet into the ConfigMap XP reads.
    @Test
    void aConfigWhoseConfigMapLagsIsNot()
    {
        final Xp8Config config = vhostConfig( null, Xp8ConfigStatus.State.READY );
        config.getSpec().setData( sync.expectedData( config ) );
        configMaps.add( configMap( "main", "enabled = true" ) );

        assertEquals( Xp8ConfigStatus.State.PENDING, label.loadedState( config ) );
    }

    @Test
    void aConfigWithTheMappingsNotLoadedByXpIsNot()
    {
        final Xp8Config config = vhostConfig( null, Xp8ConfigStatus.State.PENDING );
        config.getSpec().setData( sync.expectedData( config ) );
        configMaps.add( configMap( "main", config.getSpec().getData() ) );

        assertEquals( Xp8ConfigStatus.State.PENDING, label.loadedState( config ) );
    }

    @SuppressWarnings("unchecked")
    private Resource<Xp8Config> editable( final Xp8Config config )
    {
        final MixedOperation<Xp8Config, KubernetesResourceList<Xp8Config>, Resource<Xp8Config>> all = mock( MixedOperation.class );
        final NonNamespaceOperation<Xp8Config, KubernetesResourceList<Xp8Config>, Resource<Xp8Config>> inNs =
            mock( NonNamespaceOperation.class );
        final Resource<Xp8Config> resource = mock( Resource.class );
        when( sync.clients.xp8Configs() ).thenReturn( all );
        when( all.inNamespace( "ns" ) ).thenReturn( inNs );
        when( inNs.withName( "main-vhosts" ) ).thenReturn( resource );
        when( resource.get() ).thenReturn( config );
        when( resource.lockResourceVersion( any() ) ).thenReturn( resource );
        when( resource.replace( any() ) ).thenAnswer( i -> i.getArgument( 0 ) );
        return resource;
    }

    private static Xp8Config vhostConfig( final String data, final Xp8ConfigStatus.State state )
    {
        final Xp8Config config = new Xp8Config();
        config.setMetadata( new ObjectMetaBuilder().withName( "main-vhosts" ).withNamespace( "ns" ).withResourceVersion( "1" ).build() );
        final Xp8ConfigSpec spec = new Xp8ConfigSpec();
        spec.setNodeGroup( "main" );
        spec.setFile( VHOST_FILE );
        spec.setData( data );
        config.setSpec( spec );
        if ( state != null )
        {
            final Xp8ConfigStatus status = new Xp8ConfigStatus();
            status.setState( state );
            config.setStatus( status );
        }
        return config;
    }

    private static ConfigMap configMap( final String nodeGroup, final String vhostData )
    {
        return new ConfigMapBuilder().withNewMetadata()
            .withName( nodeGroup )
            .withNamespace( "ns" )
            .withLabels( Map.of( "enonic.nodeGroup", nodeGroup ) )
            .endMetadata()
            .withData( Map.of( VHOST_FILE, vhostData ) )
            .build();
    }

    private static Ingress adminIngress()
    {
        return new IngressBuilder().withNewMetadata()
            .withName( "admin" )
            .withNamespace( "ns" )
            .withAnnotations( Map.of( "enonic.cloud/xp8.vhost.mapping.1.source", "/", "enonic.cloud/xp8.vhost.mapping.1.target", "/admin" ) )
            .endMetadata()
            .withNewSpec()
            .addNewRule()
            .withHost( "env.example.com" )
            .withNewHttp()
            .addNewPath()
            .withPath( "/" )
            .withNewBackend()
            .withNewService()
            .withName( "main" )
            .withNewPort()
            .withNumber( 8080 )
            .endPort()
            .endService()
            .endBackend()
            .endPath()
            .endHttp()
            .endRule()
            .endSpec()
            .build();
    }
}
