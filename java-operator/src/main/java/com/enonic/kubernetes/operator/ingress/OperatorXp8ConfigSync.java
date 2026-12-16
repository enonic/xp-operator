package com.enonic.kubernetes.operator.ingress;

import com.enonic.kubernetes.common.SingleRun;
import com.enonic.kubernetes.crd.v1.Xp8Config;
import com.enonic.kubernetes.kubernetes.Clients;
import com.enonic.kubernetes.kubernetes.Searchers;
import com.enonic.kubernetes.kubernetes.commands.K8sLogHelper;
import com.enonic.kubernetes.kubernetes.Informers;
import com.enonic.kubernetes.operator.helpers.InformerEventHandler;
import io.fabric8.kubernetes.api.model.networking.v1.HTTPIngressPath;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.networking.v1.IngressRule;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.runtime.server.event.ServerStartupEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.enonic.kubernetes.common.Configuration.cfgBool;
import static com.enonic.kubernetes.common.Configuration.cfgStr;
import static com.enonic.kubernetes.kubernetes.Predicates.inNamespace;
import static com.enonic.kubernetes.kubernetes.Predicates.inSameNamespaceAs;
import static com.enonic.kubernetes.kubernetes.Predicates.isDeleted;
import static java.util.stream.Collectors.groupingBy;

/**
 * This operator class collects all annotated ingresses and creates the VHost configuration for XP
 */
@Singleton
public class OperatorXp8ConfigSync
    extends InformerEventHandler<Xp8Config>
    implements Runnable, ApplicationEventListener<ServerStartupEvent>
{
    private static final Logger LOG = LoggerFactory.getLogger( OperatorXp8ConfigSync.class );

    private final SingleRun singleRun = new SingleRun( OperatorXp8ConfigSync.class.getSimpleName() );

    @Inject
    Clients clients;

    @Inject
    Searchers searchers;

    @Inject
    Informers informers;

    @Override
    public void onApplicationEvent( ServerStartupEvent event )
    {
        listen( informers.xp8ConfigInformer() );
        scheduleSync( this );
    }

    // A deployment's vhost config is created after its ingresses, and the sync that follows rendering can run before
    // the informer has it: synced once it is there, it has the mappings from the start instead of a sync later.
    @Override
    protected void onNewAdd( final Xp8Config newResource )
    {
        if ( isVHostConfig( newResource ) )
        {
            handle( newResource.getMetadata().getNamespace() );
        }
    }

    @Override
    public void onUpdate( final Xp8Config oldResource, final Xp8Config newResource )
    {
        // Its own edits; ingress changes are handled by OperatorIngress
    }

    @Override
    public void onDelete( final Xp8Config oldResource, final boolean deletedFinalStateUnknown )
    {
        // Do nothing
    }

    private static boolean isVHostConfig( final Xp8Config config )
    {
        return Objects.equals( config.getSpec().getFile(), cfgStr( "operator.charts.values.files.vhosts" ) );
    }

    @Override
    public void run()
    {
        singleRun.run( this::sync );
    }

    private void sync()
    {
        searchers.xp8Config().stream().collect( groupingBy( r -> r.getMetadata().getNamespace() ) ).
            keySet().
            forEach( this::handle );
    }

    public static Set<Mapping> getAnnotationMappings( final Ingress ingress )
    {
        Set<Mapping> result = new HashSet<>();
        String prefix = cfgStr( "operator.charts.values.annotationKeys.vhostMapping" );
        Map<String, String> annotations = ingress.getMetadata().getAnnotations();

        // Collect all mapping prefixes
        Set<String> mPrefix = new HashSet<>();
        for (Map.Entry<String, String> e : annotations.entrySet()) {
            if (e.getKey().startsWith( prefix ) && e.getKey().endsWith( ".source" )) {
                mPrefix.add( e.getKey().replace( ".source", "" ) );
            }
        }

        // Create mappings
        for (String m : mPrefix) {
            Function<String, String> g = ( k ) -> annotations.get( m + "." + k );
            try {
                String name = m.replace( prefix, ingress.getMetadata().getName() + "-" );
                Mapping.IdProviderSettings idProviders = Mapping.parseIdProviders( g.apply( Mapping.ID_PROVIDER ) );
                result.add( new Mapping( name, g.apply( "host" ), g.apply( "source" ), g.apply( "target" ), idProviders.idProviders(),
                                            g.apply( "endpoint" ), g.apply( "allow" ), idProviders.flows(),
                                            idProviders.authorizationServers(), idProviders.issuesFor(),
                                            Mapping.parseContext( g.apply( "context" ) ) ) );
            } catch (Exception e) {
                LOG.warn( String.format( "Invalid vhost mappings on ingress '%s'", ingress.getMetadata().getName() ) );
            }
        }

        return result;
    }

    public void handle( final String namespace )
    {
        // Trigger update on each vHost config in the namespace
        final String file = cfgStr( "operator.charts.values.files.vhosts" );
        searchers.xp8Config().stream().
            filter( inNamespace( namespace ) ).
            filter( isDeleted().negate() ).
            filter( xp8config -> Objects.equals( xp8config.getSpec().getFile(), file ) ).
            forEach( xp8Config -> handle( namespace, xp8Config ) );
    }

    private void handle( final String namespace, final Xp8Config xp8Config )
    {
        final String data = expectedData( xp8Config );

        // Update if needed
        if (!Objects.equals( xp8Config.getSpec().getData(), data )) {
            LOG.debug("Syncing vhost ConfigMap: {} in {}", xp8Config.getMetadata().getName(), xp8Config.getMetadata().getNamespace());

            K8sLogHelper.logEdit( clients.xp8Configs().
                inNamespace( xp8Config.getMetadata().getNamespace() ).
                withName( xp8Config.getMetadata().getName() ), c -> {
                c.getSpec().setData( data );
                return c;
            } );
        }
    }

    /**
     * The data a vhost config has when it holds the mappings of every ingress in its namespace for its node group.
     */
    public String expectedData( final Xp8Config xp8Config )
    {
        // Create a list ['all', '<nodeGroup>']
        List<String> nodeGroups = Arrays.asList( cfgStr( "operator.charts.values.allNodesKey" ), xp8Config.getSpec().getNodeGroup() );

        // Collect all relevant ingresses
        List<Ingress> ingresses = searchers.ingress().stream().
            filter( inSameNamespaceAs( xp8Config ) ).
            filter( isDeleted().negate() ).
            filter( ingress -> hasMappingsWithNodeGroups( ingress, nodeGroups ) ).
            collect( Collectors.toList() );

        return createVHostData( ingresses, nodeGroups );
    }

    private boolean hasMappingsWithNodeGroups( final Ingress ingress, final List<String> nodeGroups )
    {
        Set<Mapping> targetMappings = getAnnotationMappings( ingress );

        // No mappings
        if (targetMappings.isEmpty()) {
            return false;
        }

        // No rules
        if (ingress.getSpec().getRules() == null) {
            return false;
        }

        for (IngressRule rule : ingress.getSpec().getRules()) {
            // No paths
            if (rule.getHttp() == null || rule.getHttp().getPaths() == null) {
                return false;
            }

            for (HTTPIngressPath path : rule.getHttp().getPaths()) {
                // No backend
                if (path.getBackend() == null || path.getBackend().getService().getName() == null || path.getBackend().getService().getPort() == null) {
                    return false;
                }

                // Get service and port
                String service = path.getBackend().getService().getName();
                Integer port = path.getBackend().getService().getPort().getNumber();

                // Only if service is the same as a nodegroup and the port is one a mapping serves
                if (nodeGroups.contains( service ) && targetMappings.stream().anyMatch( m -> port != null && m.port() == port )) {
                    return true;
                }
            }
        }

        // Return false by default
        return false;
    }

    static String createVHostData( final List<Ingress> ingresses, final List<String> nodeGroups )
    {
        StringBuilder sb = new StringBuilder( vhostDefaults( cfgBool( "operator.vhost.localhost" ) ) );

        // Iterate over all ingresses
        for (Ingress ingress : ingresses) {
            addVHostMappings( sb, ingress, nodeGroups );
        }

        return sb.toString();
    }

    private static void addVHostMappings( final StringBuilder sb, final Ingress ingress, final List<String> nodeGroups )
    {
        Set<Mapping> mappings = getAnnotationMappings( ingress );

        // Iterate over rules
        for (IngressRule rule : ingress.getSpec().getRules()) {
            // Iterate over mappings
            for (Mapping mapping : mappings) {
                // Set rule host if missing
                if (mapping.host() == null) {
                    mapping = mapping.withHost( rule.getHost() );
                }

                // If host matches and the mapping applies to a path of a node group, once per rule:
                // a management mapping covers several paths
                if (mapping.host().equals( rule.getHost() ) && rule.getHttp() != null && rule.getHttp().getPaths() != null) {
                    final Mapping m = mapping;
                    boolean applies = rule.getHttp().getPaths().stream().
                        filter( path -> nodeGroups.contains( path.getBackend().getService().getName() ) ).
                        anyMatch( path -> m.appliesTo( path.getPath(), path.getBackend().getService().getPort().getNumber() ) );
                    if (applies) {
                        addVHostMappings( sb, mapping );
                    }
                }
            }
        }
    }

    /**
     * The start of every vhost configuration. The localhost mapping serves XP to anything that reaches a pod's web
     * port with Host: localhost, e.g. through kubectl port-forward, without an ingress, so it is only there when the
     * operator is configured to add it.
     */
    static String vhostDefaults( final boolean localhost )
    {
        if ( !localhost )
        {
            return "enabled = true";
        }
        return """
            enabled = true

            mapping.localhost.host = localhost
            mapping.localhost.source = /
            mapping.localhost.target = /
            mapping.localhost.idProvider.system = default""";
    }

    static void addVHostMappings( final StringBuilder sb, final Mapping m )
    {
        sb.append( "\n\n" );
        sb.append( String.format( "mapping.%s.host=%s\n", m.name(), m.host() ) );
        sb.append( String.format( "mapping.%s.source=%s\n", m.name(), m.source() ) );
        sb.append( String.format( "mapping.%s.target=%s", m.name(), m.target() ) );
        if (m.endpoint() != null) {
            sb.append( String.format( "\nmapping.%s.endpoint=%s", m.name(), m.endpoint() ) );
        }
        for (Map.Entry<String, String> e : m.idProviders().entrySet()) {
            final String idProvider = e.getKey();
            sb.append( String.format( "\nmapping.%s.idProvider.%s=%s", m.name(), idProvider, e.getValue() ) );
            String flows = m.flows().get( idProvider );
            if (flows != null) {
                sb.append( String.format( "\nmapping.%s.idProvider.%s.flows=%s", m.name(), idProvider, flows ) );
            }
            String authorizationServer = m.authorizationServers().get( idProvider );
            if (authorizationServer != null) {
                sb.append( String.format( "\nmapping.%s.idProvider.%s.authorizationServer=%s", m.name(), idProvider,
                                          authorizationServer ) );
            }
            String issuesFor = m.issuesFor().get( idProvider );
            if (issuesFor != null) {
                sb.append( String.format( "\nmapping.%s.idProvider.%s.issuesFor=%s", m.name(), idProvider, issuesFor ) );
            }
        }
        if (m.allow() != null) {
            sb.append( String.format( "\nmapping.%s.allow=%s", m.name(), m.allow() ) );
        }
        for (Map.Entry<String, String> e : m.context().entrySet()) {
            sb.append( String.format( "\nmapping.%s.context.%s=%s", m.name(), e.getKey().replace( ":", "\\:" ), e.getValue() ) );
        }
    }
}
