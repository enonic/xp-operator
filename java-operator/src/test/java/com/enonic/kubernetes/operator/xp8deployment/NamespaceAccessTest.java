package com.enonic.kubernetes.operator.xp8deployment;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NamespaceAccessTest
{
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
    void listingTheNamespaceIsAccess()
    {
        when( inNs.list( any( ListOptions.class ) ) ).thenReturn( new ServiceAccountList() );

        assertTrue( OperatorXp8DeploymentTemplate.hasNamespaceAccess( k8s, "ns" ) );
    }

    // The operator's RoleBinding is not effective yet.
    @Test
    void aRefusalIsNoAccess()
    {
        when( inNs.list( any( ListOptions.class ) ) ).thenThrow( refused( 403 ) );

        assertFalse( OperatorXp8DeploymentTemplate.hasNamespaceAccess( k8s, "ns" ) );
    }

    @Test
    void otherFailuresAreThrown()
    {
        when( inNs.list( any( ListOptions.class ) ) ).thenThrow( refused( 500 ) );

        final KubernetesClientException e =
            assertThrows( KubernetesClientException.class, () -> OperatorXp8DeploymentTemplate.hasNamespaceAccess( k8s, "ns" ) );

        assertEquals( 500, e.getCode() );
    }

    private static KubernetesClientException refused( final int code )
    {
        return new KubernetesClientException( "refused", code, null );
    }
}
