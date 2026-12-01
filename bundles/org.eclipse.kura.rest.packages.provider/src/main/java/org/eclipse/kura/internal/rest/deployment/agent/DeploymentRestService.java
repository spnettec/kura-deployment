/*******************************************************************************
 * Copyright (c) 2023, 2025 Eurotech and/or its affiliates and others
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *  Eurotech
 *******************************************************************************/
package org.eclipse.kura.internal.rest.deployment.agent;

import static org.eclipse.kura.rest.deployment.agent.api.Validable.validate;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.apache.commons.io.IOUtils;
import org.eclipse.kura.deployment.agent.DeploymentAgentService;
import org.eclipse.kura.deployment.agent.MarketplacePackageDescriptor;
import org.eclipse.kura.rest.deployment.agent.api.DeploymentRequestStatus;
import org.eclipse.kura.rest.deployment.agent.api.DescriptorRequest;
import org.eclipse.kura.rest.deployment.agent.api.InstallRequest;
import org.osgi.service.deploymentadmin.DeploymentAdmin;
import org.osgi.service.deploymentadmin.DeploymentPackage;
import org.osgi.service.useradmin.Role;
import org.osgi.service.useradmin.UserAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.EntityPart;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@Path("/deploy/v2")
public class DeploymentRestService {

    private static final Logger logger = LoggerFactory.getLogger(DeploymentRestService.class);

    private static final String JAVA_IO_TMPDIR = "java.io.tmpdir";

    private static final String KURA_PERMISSION_REST_DEPLOY_ROLE = "kura.permission.rest.deploy";
    private static final String ERROR_INSTALLING_PACKAGE = "Error installing deployment package: ";
    private static final String ERROR_UNINSTALLING_PACKAGE = "Error uninstalling deployment package: ";
    private static final String BAD_REQUEST_MESSAGE = "Bad request";

    private DeploymentAdmin deploymentAdmin;
    private DeploymentAgentService deploymentAgentService;
    private UserAdmin userAdmin;

    public void setUserAdmin(UserAdmin userAdmin) {
        this.userAdmin = userAdmin;
        this.userAdmin.createRole(KURA_PERMISSION_REST_DEPLOY_ROLE, Role.GROUP);
    }

    public void setDeploymentAdmin(DeploymentAdmin deploymentAdmin) {
        this.deploymentAdmin = deploymentAdmin;
    }

    public void setDeploymentAgentService(DeploymentAgentService deploymentAgentService) {
        this.deploymentAgentService = deploymentAgentService;
    }

    /**
     * GET method.
     *
     * Provides the list of all the deployment packages installed and tracked by the
     * framework.
     *
     * @return a list of {@link DeploymentPackageInfo}
     */
    @GET
    @RolesAllowed("deploy")
    @Produces(MediaType.APPLICATION_JSON)
    public List<DeploymentPackageInfo> listDeploymentPackages() {

        List<DeploymentPackageInfo> deploymentPackageInfos = new ArrayList<>();
        List<DeploymentPackage> deploymentPackages = Arrays.asList(this.deploymentAdmin.listDeploymentPackages());

        deploymentPackages.forEach(
                dp -> deploymentPackageInfos.add(new DeploymentPackageInfo(dp.getName(), dp.getVersion().toString())));

        return deploymentPackageInfos;
    }

    /**
     * PUT method.
     *
     * Provides the Eclipse Marketplace Package Descriptor information of the
     * deployment package identified by URL passed as query parameter.
     * 
     * @param DescriptorRequest
     *
     * @return a list of {@link MarketplacePackageDescriptor}
     */
    @PUT
    @RolesAllowed("deploy")
    @Path("/_packageDescriptor")
    @Produces(MediaType.APPLICATION_JSON)
    public MarketplacePackageDescriptor getMarketplacePackageDescriptor(DescriptorRequest descriptorRequest) {
        validate(descriptorRequest, BAD_REQUEST_MESSAGE);
        String url = descriptorRequest.getUrl();

        MarketplacePackageDescriptor descriptor;

        if (Objects.isNull(url) || url.isEmpty()) {
            throw new WebApplicationException(Response.status(Response.Status.BAD_REQUEST).type(MediaType.TEXT_PLAIN)
                    .entity("Missing URL parameter").build());
        }

        if (!isEclipseMarketplaceUrl(url)) {
            throw new WebApplicationException(Response.status(Response.Status.BAD_REQUEST).type(MediaType.TEXT_PLAIN)
                    .entity("The URL passed as argument does not belong to the Eclipse Marketplace").build());
        }

        final String[] urlStrings = url.split("=");
        if (urlStrings.length != 2 || Objects.isNull(urlStrings[1]) || urlStrings[1].isEmpty()) {
            throw new WebApplicationException(Response.status(Response.Status.BAD_REQUEST).type(MediaType.TEXT_PLAIN)
                    .entity("The URL passed as argument does not contain a valid node id").build());
        }

        final String descriptorUrl = String.format("https://marketplace.eclipse.org/node/%s/api/p", urlStrings[1]);
        try {
            descriptor = this.deploymentAgentService.getMarketplacePackageDescriptor(descriptorUrl);
        } catch (Exception e) {
            logger.warn("Error checking marketplace package descriptor ({})", e.getClass().getSimpleName());
            throw new WebApplicationException(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .type(MediaType.TEXT_PLAIN).entity("Error checking marketplace package descriptor").build());
        }

        return descriptor;
    }

    private boolean isEclipseMarketplaceUrl(String url) {
        final Pattern marketplaceUrlRegexp = Pattern
                .compile("https?:\\/\\/marketplace.eclipse.org/marketplace-client-intro\\?mpc_install=.*");
        return marketplaceUrlRegexp.matcher(url).matches();
    }

    /**
     * POST method.
     *
     * Installs the deployment package specified in the {@link InstallRequest}. If
     * the request was already issued for
     * the same {@link InstallRequest}, it returns the status of the installation
     * process.
     *
     * @param installRequest
     * @return a {@link DeploymentRequestStatus} object that represents the status
     *         of the installation request
     */
    @POST
    @RolesAllowed("deploy")
    @Path("/_install")
    @Produces(MediaType.APPLICATION_JSON)
    public DeploymentRequestStatus installDeploymentPackage(InstallRequest installRequest) {
        validate(installRequest, BAD_REQUEST_MESSAGE);
        String url = installRequest.getUrl();

        if (this.deploymentAgentService.isInstallingDeploymentPackage(url)) {
            return DeploymentRequestStatus.INSTALLING;
        }

        try {
            this.deploymentAgentService.installDeploymentPackageAsync(url);
        } catch (Exception e) {
            throw new WebApplicationException(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .type(MediaType.TEXT_PLAIN).entity("Error installing deployment package").build());
        }

        return DeploymentRequestStatus.REQUEST_RECEIVED;
    }

    /**
     * POST method.
     *
     * Installs the deployment package uploaded through HTTP POST method
     * (multipart/form-data).
     *
     * @param uploadedInputStread
     * @param fileDetails
     * @return a {@link DeploymentRequestStatus} object that represents the status
     *         of the installation request
     */
    @POST
    @RolesAllowed("deploy")
    @Path("/_upload")
    @LimitConcurrentUploads
    @LimitMultipartRequestEntitySize
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public DeploymentRequestStatus installMultipartDeploymentPackage(List<EntityPart> parts,
            @Context ContainerRequestContext requestContext) throws IOException {
        // The standard entity-list reader handles a missing file without the
        // nullable @FormParam EntityPart injection failure in Jersey 3.1.9.
        EntityPart file = parts == null ? null : parts.stream()
                .filter(part -> "file".equals(part.getName())).findFirst().orElse(null);
        return installUploadedDeploymentPackage(file, file == null ? null : file.getContent(), requestContext);
    }

    public DeploymentRequestStatus installUploadedDeploymentPackage(EntityPart part,
            InputStream uploadedInputStream, ContainerRequestContext requestContext) {

        logger.info("received package upload");

        final Optional<String> filename = Optional.ofNullable(part).flatMap(EntityPart::getFileName);

        if (!filename.isPresent()) {
            // the upload slot, if any, is released by the concurrent upload limiter when the response is sent
            throw new WebApplicationException(Response.status(Response.Status.BAD_REQUEST)
                    .type(MediaType.TEXT_PLAIN)
                    .entity("Missing file")
                    .build());
        }

        final ConcurrentUploadLimiter.Guard guard = ConcurrentUploadLimiter.guardFromContext(requestContext)
                .orElseThrow(() -> new IllegalStateException("concurrent upload guard has not been set"));

        final String uploadedFileName = filename.get();
        File file = null;

        try {
            final String uploadedFileLocation =
                    System.getProperty(JAVA_IO_TMPDIR) + File.separator + UUID.randomUUID() + ".dp";

            try {
                Files.deleteIfExists(Paths.get(uploadedFileLocation));
            } catch (IOException e) {
                logger.warn("Cannot delete file: {}", uploadedFileLocation);
                throw new WebApplicationException(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .type(MediaType.TEXT_PLAIN)
                        .entity(ERROR_INSTALLING_PACKAGE + uploadedFileName)
                        .build());
            }

            file = new File(uploadedFileLocation);
            try {
                if (!file.createNewFile()) {
                    throw new IOException("File " + uploadedFileLocation + " was not created");
                }
                file.deleteOnExit();
            } catch (IOException e) {
                logger.warn("Cannot create file: {}, caused by", file, e);
                throw new WebApplicationException(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .type(MediaType.TEXT_PLAIN)
                        .entity(ERROR_INSTALLING_PACKAGE + uploadedFileName)
                        .build());
            }

            try (FileOutputStream os = new FileOutputStream(file);
                    InputStream in = uploadedInputStream) {
                IOUtils.copy(in, os);
            } catch (IOException e) {
                logger.warn("Error writing file to : {}, caused by", file.getAbsolutePath(), e);
                throw new WebApplicationException(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .type(MediaType.TEXT_PLAIN)
                        .entity(ERROR_INSTALLING_PACKAGE + uploadedFileName)
                        .build());
            }
            logger.info("Deployment package \"{}\" uploaded to: {}", uploadedFileName, file.getAbsolutePath());

            try {
                String fileUrl = file.toURI().toURL().toString();

                guard.onInstallStarting(fileUrl);
                this.deploymentAgentService.installDeploymentPackageAsync(fileUrl);
                guard.onInstallStarted(fileUrl);

            } catch (Exception e) {
                guard.onFailure();
                logger.warn("Cannot install deployment package : {}, caused by", uploadedFileName, e);
                throw new WebApplicationException(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .type(MediaType.TEXT_PLAIN)
                        .entity(ERROR_INSTALLING_PACKAGE + uploadedFileName)
                        .build());
            }
        } catch (final Exception e) {
            deleteUploadedFile(file);
            throw e;
        }

        return DeploymentRequestStatus.REQUEST_RECEIVED;
    }

    /**
     * DELETE method.
     *
     * Uninstalls the deployment package identified by the specified name. If the
     * request was already issued, it reports
     * the status of the uninstallation operation.
     *
     * @param name
     * @return a {@link DeploymentRequestStatus} object that represents the status
     *         of the uninstallation request
     */
    @DELETE
    @RolesAllowed("deploy")
    @Path("/{name}")
    @Produces(MediaType.APPLICATION_JSON)
    public DeploymentRequestStatus uninstallDeploymentPackage(@PathParam("name") String name) {
        if (this.deploymentAgentService.isUninstallingDeploymentPackage(name)) {
            return DeploymentRequestStatus.UNINSTALLING;
        }
        try {
            this.deploymentAgentService.uninstallDeploymentPackageAsync(name);
        } catch (Exception e) {
            throw new WebApplicationException(Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .type(MediaType.TEXT_PLAIN).entity(ERROR_UNINSTALLING_PACKAGE + name).build());
        }

        return DeploymentRequestStatus.REQUEST_RECEIVED;
    }

    private static void deleteUploadedFile(File file) {
        if (file == null) {
            return;
        }

        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException e) {
            logger.warn("Cannot delete uploaded file: {}", file.getAbsolutePath(), e);
        }
    }
}
