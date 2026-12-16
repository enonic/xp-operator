package com.enonic.kubernetes.operator.xp8deployment;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.api.model.ServiceAccountList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.ServiceAccountResource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NamespaceAccessTest
{
    private static final Duration POLL = Duration.ofMillis( 1 );

    private final KubernetesClient k8s = mock( KubernetesClient.class );

    @SuppressWarnings("unchecked")
    private final MixedOperation<ServiceAccount, ServiceAccountList, ServiceAccountResource> all = mock( MixedOperation.class );

    @SuppressWarnings("unchecked")
    private final NonNamespaceOperation<ServiceAccount, ServiceAccountList, ServiceAccountResource> inNs =
        mock( NonNamespaceOperation.class );

    @BeforeEach
    void setUp()
    {
        when( k8s.serviceAccounts() ).thenReturn( all );
        when( all.inNamespace( "ns" ) ).thenReturn( inNs );
    }

    @Test
    void accessGrantedAfterRefusalsIsAwaited()
    {
        when( inNs.list( any( ListOptions.class ) ) ).thenThrow( refused( 403 ) )
            .thenThrow( refused( 403 ) )
            .thenReturn( new ServiceAccountList() );

        assertDoesNotThrow( () -> OperatorXp8DeploymentTemplate.awaitNamespaceAccess( k8s, "ns", Duration.ofSeconds( 5 ), POLL ) );

        verify( inNs, times( 3 ) ).list( any( ListOptions.class ) );
    }

    @Test
    void otherFailuresAreNotRetried()
    {
        when( inNs.list( any( ListOptions.class ) ) ).thenThrow( refused( 500 ) );

        final KubernetesClientException e = assertThrows( KubernetesClientException.class,
                                                          () -> OperatorXp8DeploymentTemplate.awaitNamespaceAccess( k8s, "ns",
                                                                                                                    Duration.ofSeconds( 5 ),
                                                                                                                    POLL ) );

        assertEquals( 500, e.getCode() );
        verify( inNs, times( 1 ) ).list( any( ListOptions.class ) );
    }

    @Test
    void refusalPastTheTimeoutIsThrown()
    {
        when( inNs.list( any( ListOptions.class ) ) ).thenThrow( refused( 403 ) );

        final KubernetesClientException e = assertThrows( KubernetesClientException.class,
                                                          () -> OperatorXp8DeploymentTemplate.awaitNamespaceAccess( k8s, "ns",
                                                                                                                    Duration.ofMillis( 20 ),
                                                                                                                    POLL ) );

        assertEquals( 403, e.getCode() );
    }

    private static KubernetesClientException refused( final int code )
    {
        return new KubernetesClientException( "refused", code, null );
    }
}
