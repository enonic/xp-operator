package com.enonic.kubernetes.operator.ingress;

import com.enonic.kubernetes.common.SingleRun;
import com.enonic.kubernetes.crd.v1.Xp8Config;
import com.enonic.kubernetes.crd.v1.Xp8ConfigStatus;
import com.enonic.kubernetes.kubernetes.Clients;
import com.enonic.kubernetes.kubernetes.Informers;
import com.enonic.kubernetes.kubernetes.Searchers;
import com.enonic.kubernetes.kubernetes.commands.K8sLogHelper;
import com.enonic.kubernetes.operator.helpers.InformerEventHandler;

import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.networking.v1.HTTPIngressPath;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.networking.v1.IngressRule;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.runtime.server.event.ServerStartupEvent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.enonic.kubernetes.common.Configuration.cfgStr;
import static com.enonic.kubernetes.kubernetes.Predicates.inSameNamespaceAs;
import static com.enonic.kubernetes.kubernetes.Predicates.isDeleted;
import static com.enonic.kubernetes.kubernetes.Predicates.onCondition;

/**
 * This operator class triggers vhost sync on Ingress changes
 */
@Singleton
public class OperatorIngressLabel
    extends InformerEventHandler<Xp8Config>
    implements Runnable, ApplicationEventListener<ServerStartupEvent>
{
    private static final Logger LOG = LoggerFactory.getLogger( OperatorIngressLabel.class );

    private final SingleRun singleRun = new SingleRun( OperatorIngressLabel.class.getSimpleName() );

    @Inject
    Clients clients;

    @Inject
    Searchers searchers;

    @Inject
    Informers informers;

    @Inject
    OperatorXp8ConfigSync operatorXp8ConfigSync;

    @Override
    public void onApplicationEvent( ServerStartupEvent event )
    {
        listen( informers.xp8ConfigInformer() );
        scheduleSync( this );
    }

    @Override
    protected void onNewAdd( final Xp8Config newR )
    {
        // Do nothing
    }

    @Override
    public void onUpdate( final Xp8Config oldR, final Xp8Config newR )
    {
        if ( Objects.equals( oldR, newR ) )
        {
            return;
        }
        // Only handle if this is a vhost config and it is loaded
        onCondition( newR, c -> {
            LOG.debug( "onUpdate Xp8Config: {} in {}", newR.getMetadata().getNamespace(), newR.getMetadata().getName() );
            this.handle( c );
        }, this::isVHostConfig, ( c ) -> c.getStatus() != null && c.getStatus().getState() == Xp8ConfigStatus.State.READY );
    }

    @Override
    public void onDelete( final Xp8Config oldR, final boolean deletedFinalStateUnknown )
    {
        // Do nothing
    }

    @Override
    public void run()
    {
        singleRun.run( this::sync );
    }

    private void sync()
    {
        LOG.debug( "Resync Ingress status" );

        searchers.ingress()
            .stream()
            .filter( isDeleted().negate() )
            .filter( OperatorIngressLabel::awaitsVhost )
            .forEach( this::setStatus );
    }

    private void handle( final Xp8Config xp8Config )
    {
        searchers.ingress()
            .stream()
            .filter( inSameNamespaceAs( xp8Config ) )
            .filter( isDeleted().negate() )
            .filter( OperatorIngressLabel::awaitsVhost )
            .forEach( this::setStatus );
    }

    /**
     * Labelled as not loaded, or never labelled at all: the label edit on create fails until the
     * operator's role exists in a new namespace, and nothing else labels the ingress afterwards.
     */
    static boolean awaitsVhost( final Ingress ingress )
    {
        final String key = cfgStr( "operator.charts.values.labelKeys.ingressVhostLoaded" );
        final Map<String, String> labels = ingress.getMetadata().getLabels();
        if ( labels != null && labels.containsKey( key ) )
        {
            return "false".equals( labels.get( key ) );
        }
        final Map<String, String> annotations = ingress.getMetadata().getAnnotations();
        final String prefix = cfgStr( "operator.charts.values.annotationKeys.vhostMapping" );
        return annotations != null && annotations.keySet().stream().anyMatch( k -> k.startsWith( prefix ) );
    }

    private void setStatus( final Ingress ingress )
    {
        // Collect all nodegroup vhost states
        Map<String, Xp8ConfigStatus.State> states = searchers.xp8Config()
            .stream()
            .filter( inSameNamespaceAs( ingress ) )
            .filter( isDeleted().negate() )
            .filter( this::isVHostConfig )
            .collect( Collectors.toMap( c -> c.getSpec().getNodeGroup(), this::loadedState ) );

        // Set all nodeGroups state
        if ( states.values().stream().anyMatch( s -> !s.equals( Xp8ConfigStatus.State.READY ) ) )
        {
            states.put( cfgStr( "operator.charts.values.allNodesKey" ), Xp8ConfigStatus.State.PENDING );
        }
        else
        {
            states.put( cfgStr( "operator.charts.values.allNodesKey" ), Xp8ConfigStatus.State.READY );
        }

        // Figure out state
        boolean loaded = true;
        for ( IngressRule r : ingress.getSpec().getRules() )
        {
            for ( HTTPIngressPath p : r.getHttp().getPaths() )
            {
                Xp8ConfigStatus.State pathState = states.get( p.getBackend().getService().getName() );
                if ( pathState != null && !pathState.equals( Xp8ConfigStatus.State.READY ) )
                {
                    loaded = false;
                    break;
                }
            }
        }

        // Update if true
        if ( loaded )
        {
            LOG.debug( "Label Ingress as vhost loaded: {} in {}", ingress.getMetadata().getName(), ingress.getMetadata().getNamespace() );

            K8sLogHelper.logEdit( clients.k8s()
                                      .network()
                                      .v1()
                                      .ingresses()
                                      .inNamespace( ingress.getMetadata().getNamespace() )
                                      .withName( ingress.getMetadata().getName() ), i -> {
                Map<String, String> labels = i.getMetadata().getLabels();
                if ( labels == null )
                {
                    labels = new HashMap<>();
                }
                labels.put( cfgStr( "operator.charts.values.labelKeys.ingressVhostLoaded" ), "true" );
                i.getMetadata().setLabels( labels );
                return i;
            } );
        }
    }

    /**
     * READY when XP has loaded the vhost config, the config holds the mappings of the namespace's ingresses, and its
     * node groups' ConfigMaps hold the config: a config XP loaded before it had an ingress's mappings is no proof that
     * the ingress is served.
     */
    Xp8ConfigStatus.State loadedState( final Xp8Config c )
    {
        final boolean ready = c.getStatus() != null && c.getStatus().getState() == Xp8ConfigStatus.State.READY;
        return ready && Objects.equals( c.getSpec().getData(), operatorXp8ConfigSync.expectedData( c ) ) && inConfigMaps( c )
            ? Xp8ConfigStatus.State.READY
            : Xp8ConfigStatus.State.PENDING;
    }

    private boolean inConfigMaps( final Xp8Config c )
    {
        final String nodeGroupLabel = cfgStr( "operator.charts.values.labelKeys.nodeGroup" );
        final String nodeGroup = c.getSpec().getNodeGroup();
        final boolean allNodes = nodeGroup.equals( cfgStr( "operator.charts.values.allNodesKey" ) );
        final List<ConfigMap> configMaps = searchers.configMap()
            .stream()
            .filter( inSameNamespaceAs( c ) )
            .filter( isDeleted().negate() )
            .filter( cm -> cm.getMetadata().getLabels() != null && cm.getMetadata().getLabels().containsKey( nodeGroupLabel ) )
            .filter( cm -> allNodes || nodeGroup.equals( cm.getMetadata().getLabels().get( nodeGroupLabel ) ) )
            .toList();
        return !configMaps.isEmpty() && configMaps.stream()
            .allMatch( cm -> cm.getData() != null && Objects.equals( cm.getData().get( c.getSpec().getFile() ), c.getSpec().getData() ) );
    }

    private boolean isVHostConfig( final Xp8Config c )
    {
        return c.getSpec().getFile().equals( cfgStr( "operator.charts.values.files.vhosts" ) );
    }
}
