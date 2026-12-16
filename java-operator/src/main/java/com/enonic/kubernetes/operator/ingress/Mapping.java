package com.enonic.kubernetes.operator.ingress;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * A vhost mapping of an ingress.
 *
 * @param idProviders the id providers the mapping turns on by key, each default or enabled, e.g. enonic-cloud -> default
 * @param endpoint the XP endpoint the mapping serves; unset, the web endpoint
 * @param allow    principals the mapping lets in, e.g. role:system.admin
 * @param flows    login flows by id provider key, e.g. enonic-cloud -> autologin,k8s
 * @param authorizationServers issuer URL of the authorization server by id provider key, for OAuth
 *                 discovery on a mapping that issues no tokens itself
 * @param issuesFor audiences of other mappings by id provider key, which the id provider issues tokens for on
 *                 this mapping, e.g. enonic-cloud -> https://env-mgmt.example.com
 * @param context  vhost context settings by key, e.g. api.rest.enabled -> false, in the order given
 */
@NullMarked
public record Mapping(
    String name,
    @Nullable String host,
    String source,
    String target,
    Map<String, String> idProviders,
    @Nullable String endpoint,
    @Nullable String allow,
    Map<String, String> flows,
    Map<String, String> authorizationServers,
    Map<String, String> issuesFor,
    Map<String, String> context )
{
    private static final Pattern CONTEXT_KEY = Pattern.compile( "[^\\s=#!\\\\][^\\s=\\\\]*" );

    private static final Pattern ID_PROVIDER_NAME = Pattern.compile( "[^\\s.=/\\\\|?*<>&\"':]+" );

    private static final String ROLES = "roles";

    public static final String MANAGEMENT_ENDPOINT = "management";

    public static final String ID_PROVIDER = "idProvider";

    public static final String DEFAULT = "default";

    public static final String ENABLED = "enabled";

    public static final String FLOWS = "flows";

    public static final String AUTHORIZATION_SERVER = "authorizationServer";

    public static final String ISSUES_FOR = "issuesFor";

    public static final int WEB_PORT = 8080;

    public static final int MANAGEMENT_PORT = 4848;

    public Mapping
    {
        Objects.requireNonNull( name, "name" );
        Objects.requireNonNull( source, "source" );
        Objects.requireNonNull( target, "target" );
        idProviders = Collections.unmodifiableMap( new TreeMap<>( idProviders ) );
        flows = Map.copyOf( flows );
        authorizationServers = Map.copyOf( authorizationServers );
        issuesFor = Map.copyOf( issuesFor );
        context = Collections.unmodifiableMap( new LinkedHashMap<>( context ) );
    }

    public static Map<String, String> parseContext( final @Nullable String value )
    {
        final Map<String, String> context = new LinkedHashMap<>();
        if ( value == null )
        {
            return context;
        }
        for ( String line : value.split( "\\R" ) )
        {
            if ( line.isBlank() )
            {
                continue;
            }
            final int eq = line.indexOf( '=' );
            if ( eq < 0 )
            {
                throw new IllegalArgumentException( String.format( "context line '%s' has no '='", line.strip() ) );
            }
            final String key = line.substring( 0, eq ).strip();
            if ( !CONTEXT_KEY.matcher( key ).matches() )
            {
                throw new IllegalArgumentException( String.format( "context key '%s' is not a valid configuration key", key ) );
            }
            final String setting = line.substring( eq + 1 ).strip();
            if ( setting.contains( "\\" ) )
            {
                throw new IllegalArgumentException( String.format( "context value of '%s' contains a backslash", key ) );
            }
            if ( context.put( key, setting ) != null )
            {
                throw new IllegalArgumentException( String.format( "context key '%s' is given more than once", key ) );
            }
        }
        return context;
    }

    public record IdProviderSettings(Map<String, String> idProviders, Map<String, String> flows, Map<String, String> authorizationServers,
                                     Map<String, String> issuesFor)
    {
    }

    public static IdProviderSettings parseIdProviders( final @Nullable String value )
    {
        final Map<String, String> idProviders = new TreeMap<>();
        final Map<String, String> flows = new TreeMap<>();
        final Map<String, String> authorizationServers = new TreeMap<>();
        final Map<String, String> issuesFor = new TreeMap<>();
        if ( value == null )
        {
            return new IdProviderSettings( idProviders, flows, authorizationServers, issuesFor );
        }
        final Set<String> keys = new HashSet<>();
        for ( String line : value.split( "\\R" ) )
        {
            if ( line.isBlank() )
            {
                continue;
            }
            final int eq = line.indexOf( '=' );
            if ( eq < 0 )
            {
                throw new IllegalArgumentException( String.format( "idProvider line '%s' has no '='", line.strip() ) );
            }
            final String key = line.substring( 0, eq ).strip();
            final String setting = line.substring( eq + 1 ).strip();
            if ( !keys.add( key ) )
            {
                throw new IllegalArgumentException( String.format( "idProvider key '%s' is given more than once", key ) );
            }
            final int dot = key.indexOf( '.' );
            final String idProvider = dot < 0 ? key : key.substring( 0, dot );
            checkIdProviderName( idProvider );
            if ( dot < 0 )
            {
                if ( !DEFAULT.equals( setting ) && !ENABLED.equals( setting ) )
                {
                    throw new IllegalArgumentException(
                        String.format( "id provider '%s' is '%s', not '%s' or '%s'", idProvider, setting, DEFAULT, ENABLED ) );
                }
                idProviders.put( idProvider, setting );
                continue;
            }
            final String name = key.substring( dot + 1 );
            switch ( name )
            {
                case FLOWS -> flows.put( idProvider, setting );
                case AUTHORIZATION_SERVER -> authorizationServers.put( idProvider, setting );
                case ISSUES_FOR ->
                {
                    if ( setting.isEmpty() || setting.contains( "\\" ) )
                    {
                        throw new IllegalArgumentException(
                            String.format( "%s of id provider '%s' is empty or contains a backslash", ISSUES_FOR, idProvider ) );
                    }
                    issuesFor.put( idProvider, setting );
                }
                default -> throw new IllegalArgumentException(
                    String.format( "setting '%s' of id provider '%s' is not '%s', '%s' or '%s'", name, idProvider, FLOWS,
                                   AUTHORIZATION_SERVER, ISSUES_FOR ) );
            }
        }
        if ( idProviders.values().stream().filter( DEFAULT::equals ).count() > 1 )
        {
            throw new IllegalArgumentException( String.format( "more than one id provider is '%s'", DEFAULT ) );
        }
        for ( String idProvider : concat( concat( flows.keySet(), authorizationServers.keySet() ), issuesFor.keySet() ) )
        {
            if ( !idProviders.containsKey( idProvider ) )
            {
                throw new IllegalArgumentException(
                    String.format( "id provider '%s' has settings but is not '%s' or '%s'", idProvider, DEFAULT, ENABLED ) );
            }
        }
        return new IdProviderSettings( idProviders, flows, authorizationServers, issuesFor );
    }

    private static void checkIdProviderName( final String idProvider )
    {
        if ( idProvider.isEmpty() || ROLES.equalsIgnoreCase( idProvider ) || !ID_PROVIDER_NAME.matcher( idProvider ).matches() )
        {
            throw new IllegalArgumentException( String.format( "'%s' is not an id provider name XP takes", idProvider ) );
        }
    }

    private static Set<String> concat( final Set<String> a, final Set<String> b )
    {
        final Set<String> all = new TreeSet<>( a );
        all.addAll( b );
        return all;
    }

    public Mapping withHost( final String host )
    {
        return new Mapping( name, host, source, target, idProviders, endpoint, allow, flows, authorizationServers, issuesFor, context );
    }

    /**
     * The backend port of the ingress paths the mapping applies to, or -1 for an endpoint that has
     * none.
     */
    public int port()
    {
        if ( endpoint() == null )
        {
            return WEB_PORT;
        }
        return MANAGEMENT_ENDPOINT.equals( endpoint() ) ? MANAGEMENT_PORT : -1;
    }

    /**
     * Whether the mapping applies to an ingress path. A web mapping names the path it maps as its
     * source; a management mapping covers every path routed to the management port.
     */
    public boolean appliesTo( final String path, final @Nullable Integer port )
    {
        if ( port == null || port != port() )
        {
            return false;
        }
        return endpoint() != null || source().equals( path );
    }
}
