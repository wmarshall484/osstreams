# coding=utf-8
# Licensed Materials - Property of IBM
# Copyright IBM Corp. 2015,2020
"""

Context for submission and build of topologies.

On OSStreams a topology is built into an SPL application with the
SPL compiler (``sc``) of the local install (environment variable
``STREAMS_INSTALL``) and run standalone (:py:const:`~ContextTypes.STANDALONE`),
or built into an application bundle (:py:const:`~ContextTypes.BUNDLE`) that
runs on Kubernetes. OSStreams has no Streams instance, REST API or
build service, so the contexts that submit to one are not supported.

"""

__all__ = ['ContextTypes', 'ConfigParams', 'JobConfig', 'SubmissionResult', 'submit', 'build', 'run']

import logging
import os
import os.path
import shutil
import json
import platform
import subprocess
import threading
import sys
import codecs
import tempfile
import copy
import time
import warnings

import streamsx._streams._version

__version__ = streamsx._streams._version.__version__

logger = logging.getLogger(__name__)

#
# Submission of a python graph using the Java Application API
# The JAA is reused to have a single set of code_createJSONFile that creates
# SPL, the toolkit, the bundle and submits it to the relevant
# environment
#
def submit(ctxtype, graph, config=None, username=None, password=None):
    """
    Submits a `Topology` (application) using the specified context type.

    Used to compile an application into a Streams application bundle and
    optionally execute it standalone.

    `ctxtype` defines how the application will be submitted, see :py:class:`ContextTypes`.

    Args:
        ctxtype(str): Type of context the application will be submitted to. A value from :py:class:`ContextTypes`.
        graph(Topology): The application topology to be submitted.
        config(dict): Configuration for the submission, augmented with values such as a :py:class:`JobConfig` or keys from :py:class:`ConfigParams`.
        username(str): Ignored (Streams REST API credentials, not used by OSStreams).
        password(str): Ignored (Streams REST API credentials, not used by OSStreams).

    Returns:
        SubmissionResult: Result of the submission. Content depends on :py:class:`ContextTypes`
        constant passed as `ctxtype`.
    """
    streamsx._streams._version._mismatch_check(__name__)
    graph = graph.graph

    if not graph.operators:
        raise ValueError("Topology {0} does not contain any streams.".format(graph.topology.name))

    if username or password:
        warnings.warn("username and password are ignored: OSStreams has no Streams REST API", DeprecationWarning, stacklevel=2)

    context_submitter = _SubmitContextFactory(graph, config).get_submit_context(ctxtype)
    sr = SubmissionResult(context_submitter.submit())
    sr._submitter = context_submitter
    return sr

def build(topology, config=None, dest=None, verify=None):
    """
    Build a topology to produce a Streams application bundle.

    Builds a topology using :py:func:`submit` with context type :py:const:`~ContextTypes.BUNDLE`. The result is a sab file on the local file system along
    with a job config overlay file matching the application.

    The build uses the SPL compiler of the local OSStreams install, see :py:const:`~ContextTypes.BUNDLE` for details.

    Args:
        topology(Topology): Application topology to be built.
        config(dict): Configuration for the build.
        dest(str): Destination directory for the sab and JCO files. Default is context specific.
        verify: Ignored (SSL verification of a build service, not used by OSStreams).

    Returns:
        3-element tuple containing

        - **bundle_path** (*str*): path to the bundle (sab file) or ``None`` if not created.
        - **jco_path** (*str*): path to file containing the job config overlay for the application or ``None`` if not created.
        - **result** (*SubmissionResult*): value returned from ``submit``.

    .. seealso:: :py:const:`~ContextTypes.BUNDLE`
    .. versionadded:: 1.14
    """
    sr = submit(ContextTypes.BUNDLE, topology, config=config)
    if 'bundlePath' in sr:
        if dest:
            bundle = sr['bundlePath']
            bundle_dest = os.path.join(dest, os.path.basename(bundle))
            if os.path.exists(bundle_dest): os.remove(bundle_dest)
            shutil.move(bundle, dest)
            sr['bundlePath'] = bundle_dest

            jco = sr['jobConfigPath']
            jco_dest = os.path.join(dest, os.path.basename(jco))
            if os.path.exists(jco_dest): os.remove(jco_dest)
            shutil.move(jco, dest)
            sr['jobConfigPath'] = jco_dest
        return sr['bundlePath'], sr['jobConfigPath'], sr

    return None, None, sr



class _BaseSubmitter(object):
    """
    A submitter which handles submit operations common across all submitter types..
    """
    def __init__(self, ctxtype, config, graph):
        self.ctxtype = ctxtype
        self.config = dict()
        if config is not None:
            # Make copy of config to avoid modifying
            # the callers config
            self.config.update(config)
            # When SERVICE_DEFINITION is a String, it is assumed that 
            # it is JSON SAS credentials, which must be converted to a JSON object
            service_def = self.config.get(ConfigParams.SERVICE_DEFINITION)
            if service_def:
                if isinstance(service_def, str):
                    self.config[ConfigParams.SERVICE_DEFINITION] = json.loads(service_def)
        self.config['contextType'] = str(self.ctxtype)
        if 'originator' not in self.config:
            self.config['originator'] = 'topology-' + __version__ + ':python-' + platform.python_version()
        self.graph = graph
        self.fn = None
        self.results_file = None
        self.keepArtifacts = False
        if 'topology.keepArtifacts' in self.config:
            self.keepArtifacts = self.config.get('topology.keepArtifacts')

    def _config(self):
        "Return the submit configuration"
        return self.config

    def submit(self):
        # Convert the JobConfig into overlays
        self._create_job_config_overlays()

        # encode the relevant python version information into the config
        self._add_python_info()

        # Create the json file containing the representation of the application
        try:
            self._create_json_file(self._create_full_json())
        except IOError:
            logger.error("Error writing json graph to file.")
            raise

        try:
            return self._submit_exec()
        finally:
            if not self.keepArtifacts:
                _delete_json(self)

    def _submit_exec(self):

        tk_root = self._get_toolkit_root()

        streams_install = os.environ.get('STREAMS_INSTALL')
        if not streams_install:
            raise ValueError("STREAMS_INSTALL is not set. Set it to the OSStreams install whose SPL compiler (sc) builds the application.")

        # The SPL generator, the Java operator API and the libraries
        # (Gson, JAXB) of the install.
        cp = os.pathsep.join([
            os.path.join(tk_root, "lib", "com.ibm.streamsx.topology.jar"),
            os.path.join(streams_install, "lib", "com.ibm.streams.operator.jar"),
            os.path.join(streams_install, "ext", "lib", "*")])

        jvm = _java()
        progress_fn = lambda _ : None
        submit_class = "com.ibm.streamsx.topology.context.local.StreamsContextSubmit"

        jul_cfg = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'logging.properties')
        jul = '-Djava.util.logging.config.file=' + jul_cfg

        args = [jvm, '-classpath', cp, jul, submit_class, self.ctxtype, self.fn, str(logging.getLogger().getEffectiveLevel())]
        logger.info("Generating SPL and submitting application.")
        proc_env = self._get_java_env()
        process = subprocess.Popen(args, stdin=None, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0, env=proc_env)

        stderr_thread = threading.Thread(target=_print_process_stderr, args=([process, self, progress_fn]))
        stderr_thread.daemon = True
        stderr_thread.start()

        stdout_thread = threading.Thread(target=_print_process_stdout, args=([process]))
        stdout_thread.daemon = True
        stdout_thread.start()
        process.wait()

        results_json = {}

        # Only try to read the results file if the submit was successful.
        if process.returncode == 0:
            with open(self.results_file) as _file:
                try:
                    results_json = json.loads(_file.read())
                    progress_fn(True)
                except IOError:
                    logger.error("Could not read file:" + str(_file.name))
                    progress_fn(False)
                    raise
                except json.JSONDecodeError:
                    logger.error("Could not parse results file:" + str(_file.name))
                    progress_fn(False)
                    raise
                except:
                    logger.error("Unknown error while processing results file.")
                    progress_fn(False)
                    raise
        else:
            progress_fn(False)

        results_json['return_code'] = process.returncode
        self._augment_submission_result(results_json)
        self.submission_results = results_json
        return results_json


    def _augment_submission_result(self, submission_result):
        """Allow a subclass to augment a submission result"""
        pass

    def _get_java_env(self):
        "Get the environment to be passed to the Java execution"
        return os.environ.copy()

    def _add_python_info(self):
        # Python information added to deployment
        pi = {}
        pi["prefix"] = sys.exec_prefix
        pi["version"] = sys.version
        pi['major'] = sys.version_info.major
        pi['minor'] = sys.version_info.minor
        self.config["python"] = pi

    def _create_job_config_overlays(self):
        if ConfigParams.JOB_CONFIG in self.config:
            jco = self.config[ConfigParams.JOB_CONFIG]
            del self.config[ConfigParams.JOB_CONFIG]
            jco._add_overlays(self.config)

    def _create_full_json(self):
        fj = dict()

        # Removing Streams Connection object because it is not JSON serializable, and not applicable for submission
        # Need to re-add it, since the StreamsConnection needs to be returned from the submit.
        sc = self.config.pop(ConfigParams.STREAMS_CONNECTION, None)
        fj["deploy"] = self.config.copy()
        fj["graph"] = self.graph.generateSPLGraph()

        _file = tempfile.NamedTemporaryFile(prefix="results", suffix=".json", mode="w+t", delete=False)
        _file.close()
        fj["submissionResultsFile"] = _file.name
        self.results_file = _file.name
        logger.debug("Results file created at " + _file.name)

        if sc is not None:
            self.config[ConfigParams.STREAMS_CONNECTION] = sc
        return fj

    def _create_json_file(self, fj):
        if sys.hexversion < 0x03000000:
            tf = tempfile.NamedTemporaryFile(mode="w+t", suffix=".json", prefix="splpytmp", delete=False)
        else:
            tf = tempfile.NamedTemporaryFile(mode="w+t", suffix=".json", encoding="UTF-8", prefix="splpytmp",
                                         delete=False)
        tf.write(json.dumps(fj, sort_keys=True, indent=2, separators=(',', ': ')))
        tf.close()

        self.fn = tf.name

    def _setup_views(self):
        # Link each view back to this context.
        for view in self.graph._views:
            view.stop_data_fetch()
            view._submit_context = self

    def streams_connection(self):
        raise NotImplementedError("Views need the Streams REST API, which OSStreams does not have")

    # Locations of the SPL toolkit com.ibm.streamsx.topology:
    #
    # Pypi (Python focused)
    #   A pip package that includes the SPL toolkit as
    #      streamsx/.toolkit/com.ibm.streamsx.topology
    #
    # SPL Toolkit (SPL focused):
    #   Streamsx Python packages are executed from opt/python/packages
    #   of the toolkit (PYTHONPATH=<toolkit>/opt/python/packages).
    #
    # Package installed on its own (pip install of contrib/streamsx.topology):
    #   the toolkit is $STREAMSX_TOPOLOGY_TOOLKIT, or
    #   $STREAMS_INSTALL/toolkits/com.ibm.streamsx.topology.
    #
    @staticmethod
    def _get_toolkit_root():
        # Directory of this file (streamsx/topology)
        dir = os.path.dirname(os.path.abspath(__file__))

        # This is streamsx
        dir = os.path.dirname(dir)

        # See if .toolkit exists, if so executing from
        # a pip install
        tk_root = os.path.join(dir, '.toolkit', 'com.ibm.streamsx.topology')
        if os.path.isdir(tk_root):
            return tk_root

        # Executing from the toolkit: dir is tk/opt/python/packages/streamsx
        tk_root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(dir))))
        if os.path.isfile(os.path.join(tk_root, 'lib', 'com.ibm.streamsx.topology.jar')):
            return tk_root

        # Package installed on its own (pip install): the toolkit
        # given by STREAMSX_TOPOLOGY_TOOLKIT or the one in the install.
        tk_root = os.environ.get('STREAMSX_TOPOLOGY_TOOLKIT')
        if not tk_root and os.environ.get('STREAMS_INSTALL'):
            tk_root = os.path.join(os.environ['STREAMS_INSTALL'], 'toolkits', 'com.ibm.streamsx.topology')
        if not tk_root or not os.path.isdir(tk_root):
            raise ValueError("Toolkit com.ibm.streamsx.topology not found: set STREAMSX_TOPOLOGY_TOOLKIT, or STREAMS_INSTALL to an OSStreams install that contains it.")
        return tk_root

def _java():
    """The java launcher: $JAVA_HOME/bin/java, else java on the PATH."""
    java_home = os.environ.get('JAVA_HOME')
    if java_home:
        jvm = os.path.join(java_home, "bin", "java")
        if os.path.isfile(jvm):
            return jvm
    jvm = shutil.which("java")
    if jvm is None:
        raise ValueError("Java not found. Set JAVA_HOME to a Java 17 installation or put java on the PATH.")
    return jvm


class _SubmitContextFactory(object):
    """
    Selects the submitter for a context type. Every supported context
    runs the SPL generator (Java) with the local OSStreams install.
    """
    def __init__(self, graph, config=None):
        self.graph = graph
        self.config = config

        if self.config is None:
            self.config = {}

    def get_submit_context(self, ctxtype):
        if ctxtype not in _SUPPORTED_CONTEXTS:
            raise ValueError("Context type " + str(ctxtype) + " is not supported by OSStreams. "
                "OSStreams has no Streams instance, REST API, build service or cloud service: "
                "use " + ", ".join(_SUPPORTED_CONTEXTS) + " and run the bundle on Kubernetes "
                "(see deploy/helm/osstreams).")
        logger.debug("Using the BaseSubmitter, and passing the context type through to java.")
        return _BaseSubmitter(ctxtype, self.config, self.graph)


# Used to delete the JSON file after it is no longer needed.
def _delete_json(submitter):
    for fn in [submitter.fn, submitter.results_file]:
        if fn and os.path.isfile(fn):
            os.remove(fn)


# Used by a thread which polls a subprocess's stdout and writes it to stdout
def _print_process_stdout(process):
    try:
        while True:
            line = process.stdout.readline()
            if len(line) == 0:
                process.stdout.close()
                break
            line = line.decode("utf-8").strip()
            print(line)
    except:
        logger.error("Error reading from Java subprocess stdout stream.")
        raise
    finally:
        process.stdout.close()

_JAVA_LOG_LVL = {
    # java.util.logging
    'SEVERE': logging.ERROR,
    'WARNING': logging.WARNING,
    'INFO':logging.INFO, 'CONFIG':logging.INFO,
    'FINE:':logging.DEBUG, 'FINER':logging.DEBUG, 'FINEST':logging.DEBUG,
    'FATAL': logging.CRITICAL,
    'ERROR': logging.ERROR,
    'DEBUG:':logging.DEBUG, 'TRACE':logging.DEBUG
    }

# Used by a thread which polls a subprocess's stderr and writes it to
# a logger or stderr
def _print_process_stderr(process, submitter, progress_fn):
    try:
        while True:
            line = process.stderr.readline()
            if len(line) == 0:
                process.stderr.close()
                break
            line = line.decode("utf-8").strip()
            em = line.rstrip().split(': ', 1)
            if len(em) == 2 and em[0] in _JAVA_LOG_LVL:
                if 'INFO' == em[0] and em[1].startswith('!!-streamsx-'):
                    progress_fn(em[1])
                    continue
                logger.log(_JAVA_LOG_LVL[em[0]], em[1])
                continue
            print(line, file=sys.stderr)
    except:
        logger.error("Error reading from Java subprocess stderr stream.")
        raise
    finally:
        process.stderr.close()

class ContextTypes(object):
    """
        Submission context types.

        A :py:class:`~streamsx.topology.topology.Topology` is submitted using :py:func:`submit` and a context type.
        Submission of a `Topology` generates an SPL application from it and compiles it into
        a Streams application bundle (sab file) with the SPL compiler ``sc`` of the
        OSStreams install that the environment variable **STREAMS_INSTALL** points to.

        The Streams application bundle contains all the artifacts required by an application such
        that it can be executed elsewhere, including distributing the execution of the application
        across multiple processing elements on Kubernetes.

        The context types supported by OSStreams are:

            * :py:const:`STANDALONE` - Application is executed as a local process, a Streams `standalone` application.
              Typically this is used during development or testing.
            * :py:const:`BUNDLE` - Application is compiled into a bundle, which runs on Kubernetes
              (a ``Job`` resource of the OSStreams Helm chart) or standalone.
            * :py:const:`STANDALONE_BUNDLE` - Application is compiled into a standalone bundle.
            * :py:const:`TOOLKIT` - The SPL application toolkit is generated but not compiled.

        The other context types (:py:const:`DISTRIBUTED`, :py:const:`STREAMING_ANALYTICS_SERVICE`,
        :py:const:`BUILD_ARCHIVE`, :py:const:`EDGE`, :py:const:`EDGE_BUNDLE`) submit to an IBM Streams
        instance, the Streaming Analytics service or a Cloud Pak for Data build service through their
        REST APIs. OSStreams has none of these: :py:func:`submit` rejects them.
    """
    STREAMING_ANALYTICS_SERVICE = 'STREAMING_ANALYTICS_SERVICE'
    """Submission to the Streaming Analytics service on IBM Cloud. Not supported by OSStreams."""

    DISTRIBUTED = 'DISTRIBUTED'
    """Submission to an IBM Streams instance. Not supported by OSStreams.

    OSStreams runs a bundle built with :py:const:`BUNDLE` on Kubernetes: store it in the
    bundle repository of the Helm chart and create a ``Job`` resource
    (see ``docs/modernization/KUBERNETES.md``).
    """

    STANDALONE = 'STANDALONE'
    """Build and execute locally.

    Compiles and executes the `Topology` locally in Streams standalone mode as a separate sub-process
    (``java -jar`` of the standalone bundle).
    Typically used for development and testing.

    The call to :py:func:`submit` return when (if) the application completes. An application
    completes when it has finite source streams and all tuples from those streams have been
    processed by the complete topology. If the source streams are infinite (e.g. reading tweets)
    then the standalone application will not complete.

    Environment variables:
        This environment variables define how the application is built.

        * **STREAMS_INSTALL** - Location of an OSStreams install.
        * **JAVA_HOME** - (optional) Java 17 used to generate the SPL application and run the bundle; else ``java`` on the ``PATH``.

    """

    STANDALONE_BUNDLE = 'STANDALONE_BUNDLE'
    """Create a standalone Streams application bundle.

    The `Topology` is compiled with ``sc --standalone``; the bundle runs with ``java -jar``.
    """

    BUNDLE = 'BUNDLE'
    """Create a Streams application bundle.

    The `Topology` is compiled to produce Streams application bundle (sab file).

    The resultant application can be:
        * run on Kubernetes by the OSStreams controller (Helm chart ``deploy/helm/osstreams``),
        * executed standalone for development or testing.

    The bundle must be built for the same operating system, architecture and Python version (3.12) as
    the runtime image it runs in.

    Environment variables:
        These environment variables define how the application is built.

        * **STREAMS_INSTALL** - Location of an OSStreams install.
        * **JAVA_HOME** - (optional) Java 17 used to generate the SPL application; else ``java`` on the ``PATH``.

    """
    TOOLKIT = 'TOOLKIT'
    """Creates an SPL toolkit.

    `Topology` applications are implemented as an SPL application before compilation into an Streams application
    bundle. This context type produces the intermediate SPL toolkit that is input to the SPL compiler for
    bundle creation.

    .. note::

        `TOOLKIT` is typically only used when diagnosing issues with bundle generation.
    """

    BUILD_ARCHIVE = 'BUILD_ARCHIVE'
    """Creates a build archive for a build service. Not supported by OSStreams."""

    EDGE = 'EDGE'
    """Submission to a Cloud Pak for Data build service to create an image for Edge. Not supported by OSStreams."""

    EDGE_BUNDLE = 'EDGE_BUNDLE'
    """Creates a bundle with a Cloud Pak for Data build service. Not supported by OSStreams."""


_SUPPORTED_CONTEXTS = (ContextTypes.STANDALONE, ContextTypes.BUNDLE,
    ContextTypes.STANDALONE_BUNDLE, ContextTypes.TOOLKIT)


class ConfigParams(object):
    """
    Configuration options which may be used as keys in :py:func:`submit` `config` parameter.
    """
    VCAP_SERVICES = 'topology.service.vcap'
    """Streaming Analytics service definitions including credentials in **VCAP_SERVICES** format.

    Provides the connection credentials when connecting to a Streaming Analytics service
    using context type :py:const:`~ContextTypes.STREAMING_ANALYTICS_SERVICE`.
    The ``streaming-analytics`` service to use within the service definitions is identified
    by name using :py:const:`SERVICE_NAME`.

    The key overrides the environment variable **VCAP_SERVICES**.

    The value can be:
        * Path to a local file containing a JSON representation of the VCAP services information.
        * Dictionary containing the VCAP services information.

    .. seealso:: :ref:`sas-vcap`
    """
    SERVICE_NAME = 'topology.service.name'
    """Streaming Analytics service name.

    Selects the specific Streaming Analytics service from VCAP service definitions
    defined by the the environment variable **VCAP_SERVICES** or the key :py:const:`VCAP_SERVICES` in the `submit` config.

    .. seealso:: :ref:`sas-service-name`
    """
    SPACE_NAME = 'topology.spaceName'
    """
    Key for a deployment space on a Cloud Pak for Data, when submitted to :py:const:`DISTRIBUTED`.
    When a space name is specified for an application submitted from a project in Cloud Pak for Data,
    for example from a Jupyter notebook, the resulting job will not be associated with the project and can
    therefore not be found within the project. The job will be associated with a deployment space instead.
    
    When the specified space does not exist, it will be automatically created.
    
    .. versionadded:: 1.17
    """
    CP4D_URL = 'topology.cp4d_url'
    """
    Key for specifying the URL of the Cloud Pak for Data, when submitted to :py:const:`DISTRIBUTED` from within a CP4D project
    
    .. versionadded:: 1.17
    """
    FORCE_REMOTE_BUILD = 'topology.forceRemoteBuild'
    """Force a remote build of the application.

    When submitting to :py:const:`STREAMING_ANALYTICS_SERVICE` a local build of the Streams application bundle
    will occur if the environment variable **STREAMS_INSTALL** is set. Setting this flag to `True` ignores the
    local Streams install and forces the build to occur remotely using the service.

    """
    JOB_CONFIG = 'topology.jobConfigOverlays'
    """
    Key for a :py:class:`JobConfig` object representing a job configuration for a submission.
    """
    STREAMS_CONNECTION = 'topology.streamsConnection'
    """
    Key for a :py:class:`StreamsConnection` object for connecting to a running IBM Streams instance. Only supported for Streams 4.2, 4.3. Requires environment
    variable ``STREAMS_INSTANCE_ID`` to be set.
    """
    SSL_VERIFY = 'topology.SSLVerify'
    """
    Key for the SSL verification value passed to `requests` as its ``verify``
    option for distributed contexts. By default set to `True`.

    .. note:: Only ``True`` or ``False`` is supported. Behaviour is undefined
        when passing a path to a CA_BUNDLE file or directory with
        certificates of trusted CAs.

    .. versionadded:: 1.11
    """
    SERVICE_DEFINITION = 'topology.service.definition'
    """Streaming Analytics service definition.
    Identifies the Streaming Analytics service to use. The definition can be one of

        * The `service credentials` copied from the `Service credentials` page of the service console (not the Streams console).
          Credentials are provided in JSON format. They contain such as the API key and secret, as well as connection information for the service.
        * A JSON object (`dict`) created from the `service credentials`, for example with `json.loads(service_credentials)`
        * A JSON object (`dict`) of the form: ``{ "type": "streaming-analytics", "name": "service name", "credentials": ... }``
          with the `service credentials` as the value of the ``credentials`` key. The value of the ``credentials`` key can
          be a JSON object (`dict`) or a `str` copied from the `Service credentials` page of the service console.

    This key takes precedence over :py:const:`VCAP_SERVICES` and :py:const:`SERVICE_NAME`.

    .. seealso:: :ref:`sas-service-def`
    """

    SC_OPTIONS = 'topology.sc.options'
    """
    Options to be passed to IBM Streams sc command.

    A topology is compiled into a Streams application
    bundle (`sab`) using the SPL compiler ``sc``.

    Additional options to be passed to ``sc``
    may be set using this key. The value can be a
    single string option (e.g. ``--c++std=c++11`` to select C++ 11 compilation)
    or a list of strings for multiple options.

    Setting ``sc`` options may be required when invoking SPL operators
    directly or testing SPL applications.

    .. warning::
        Options that modify the requested submission context (e.g. setting
        a different main composite) or deprecated options should not be specified.
    .. versionadded:: 1.12.10
    """

    _SPLMM_OPTIONS = 'topology.internal.splmm_options'
    """
    TBD
    """


class JobConfig(object):
    """
    Job configuration.

    `JobConfig` allows configuration of job that will result from
    submission of a :py:class:`Topology` (application).

    A `JobConfig` is set in the `config` dictionary passed to :py:func:`~streamsx.topology.context.submit`
    using the key :py:const:`~ConfigParams.JOB_CONFIG`. :py:meth:`~JobConfig.add` exists as a convenience
    method to add it to a submission configuration.

    Args:
        job_name(str): The name that is assigned to the job. A job name must be unique within a Streasm instance
            When set to `None` a system generated name is used.
        job_group(str): The job group to use to control permissions for the submitted job.
        preload(bool): Specifies whether to preload the job onto all resources in the instance, even if the job is
            not currently needed on each. Preloading the job can improve PE restart performance if the PEs are
            relocated to a new resource.
        data_directory(str): Specifies the location of the optional data directory. The data directory is a path
            within the cluster that is running the Streams instance.
        tracing: Specify the application trace level. See :py:attr:`tracing`
        space_name(str): Specifies the name of a deployment space on a CloudPak for Data system, which the job is associated with

    Example::

        # Submit a job with the name NewsIngester
        cfg = {}
        job_config = JobConfig(job_name='NewsIngester')
        job_config.add(cfg)
        context.submit('STREAMING_ANALYTICS_SERVICE', topo, cfg)

    .. seealso:: `Job configuration overlays reference <https://www.ibm.com/support/knowledgecenter/en/SSCRJU_4.2.1/com.ibm.streams.ref.doc/doc/submitjobparameters.html>`_
    """
    def __init__(self, job_name=None, job_group=None, preload=False, data_directory=None, tracing=None, space_name=None):
        self.job_name = job_name
        self.job_group = job_group
        self.preload = preload
        self.data_directory = data_directory
        self.tracing = tracing
        self._space_name = space_name
        self._pe_count = None
        self._raw_overlay = None
        self._submission_parameters = dict()
        self._comment = None

    @staticmethod
    def from_overlays(overlays):
        """Create a `JobConfig` instance from a full job configuration
        overlays object.

        All logical items, such as ``comment`` and ``job_name``, are
        extracted from `overlays`. The remaining information in the
        single job config overlay in ``overlays`` is set as ``raw_overlay``.

        Args:
            overlays(dict): Full job configuration overlays object.

        Returns:
            JobConfig: Instance representing logical view of `overlays`.

        .. versionadded:: 1.9
        """
        jc = JobConfig()
        jc.comment = overlays.get('comment')
        if 'jobConfigOverlays' in overlays:
             if len(overlays['jobConfigOverlays']) >= 1:
                 jco = copy.deepcopy(overlays['jobConfigOverlays'][0])

                 # Now extract the logical information
                 if 'jobConfig' in jco:
                     _jc = jco['jobConfig']
                     jc.job_name = _jc.pop('jobName', None)
                     jc.job_group = _jc.pop('jobGroup', None)
                     jc.preload = _jc.pop('preloadApplicationBundles', False)
                     jc.data_directory = _jc.pop('dataDirectory', None)
                     jc.tracing = _jc.pop('tracing', None)

                     for sp in _jc.pop('submissionParameters', []):
                         jc.submission_parameters[sp['name']] = sp['value']

                     if not _jc:
                         del jco['jobConfig']
                 if 'deploymentConfig' in jco:
                     _dc = jco['deploymentConfig']
                     if 'manual' == _dc.get('fusionScheme'):
                         if 'fusionTargetPeCount' in _dc:
                             jc.target_pe_count = _dc.pop('fusionTargetPeCount')
                         if len(_dc) == 1:
                             del jco['deploymentConfig']

                 if jco:
                     jc.raw_overlay = jco
        return jc

    @property
    def space_name(self):
        """
        The deployment space of a Cloud Pak for Data that the job will be associated with.
        """
        return self._space_name
    
    @space_name.setter
    def space_name(self, space_name):
        self._space_name = space_name
        
    @property
    def tracing(self):
        """
        Runtime application trace level.

        The runtime application trace level can be a string with value ``error``, ``warn``, ``info``,
        ``debug`` or ``trace``.

        In addition a level from Python ``logging`` module can be used in with ``CRITICAL`` and ``ERROR`` mapping
        to ``error``, ``WARNING`` to ``warn``, ``INFO`` to ``info`` and ``DEBUG`` to ``debug``.

        Setting tracing to `None` or ``logging.NOTSET`` will result in the job submission using the Streams instance
        application trace level.

        The value of ``tracing`` is the level as a string (``error``, ``warn``, ``info``, ``debug`` or ``trace``)
        or None.

        """
        return self._tracing

    @tracing.setter
    def tracing(self, level):
        if level is None:
            pass
        elif level in {'error', 'warn', 'info', 'debug', 'trace'}:
            pass
        elif level == logging.CRITICAL or level == logging.ERROR:
            level = 'error'
        elif level == logging.WARNING:
            level = 'warn'
        elif level == logging.INFO:
            level = 'info'
        elif level == logging.DEBUG:
            level = 'debug'
        elif level == logging.NOTSET:
            level = None
        else:
            raise ValueError("Tracing value {0} not supported.".format(level))

        self._tracing = level

    @property
    def target_pe_count(self):
        """Target processing element count.

         When submitted against a Streams instance `target_pe_count` provides
         a hint to the scheduler as to how to partition the topology
         across processing elements (processes) for the job execution. When a job
         contains multiple processing elements (PEs) then the Streams scheduler can
         distributed the PEs across the resources (hosts) running in the instance.

         When set to ``None`` (the default) no hint is supplied to the scheduler.
         The number of PEs in the submitted job will be determined by the scheduler.

         The value is only a target and may be ignored when the topology contains
         :py:meth:`~Stream.isolate` calls.

         .. note::
             Only supported in Streaming Analytics service and IBM Streams 4.2 or later.
        """
        if self._pe_count is None:
            return None
        return int(self._pe_count)

    @target_pe_count.setter
    def target_pe_count(self, count):
        if count is not None:
            count = int(count)
            if count < 1:
                raise ValueError("target_pe_count must be greater than 0.")
        self._pe_count = count

    @property
    def raw_overlay(self):
        """Raw Job Config Overlay.

        A submitted job is configured using Job Config Overlay which
        is represented as a JSON. `JobConfig` exposes Job Config Overlay
        logically with properties such as ``job_name`` and ``tracing``.
        This property (as a ``dict``) allows merging of the
        configuration defined by this object and raw representation
        of a Job Config Overlay. This can be used when a capability
        of Job Config Overlay is not exposed logically through this class.

        For example, the threading model can be set by::

            jc = streamsx.topology.context.JobConfig()
            jc.raw_overlay = {'deploymentConfig': {'threadingModel': 'manual'}}

        Any logical items set by this object **overwrite** any set with
        ``raw_overlay``. For example this sets the job name to
        to value set in the constructor (`DBIngest`) not the value
        in ``raw_overlay`` (`Ingest`)::

            jc = streamsx.topology.context.JobConfig(job_name='DBIngest')
            jc.raw_overlay = {'jobConfig': {'jobName': 'Ingest'}}

        .. note:: Contents of ``raw_overlay`` is a ``dict`` that is
             must match a single Job Config Overlay and be serializable
             as JSON to the correct format.

        .. seealso:: `Job Config Overlay reference <https://www.ibm.com/support/knowledgecenter/en/SSCRJU_4.2.1/com.ibm.streams.ref.doc/doc/submitjobparameters.html>`_

        .. versionadded:: 1.9
        """
        return self._raw_overlay

    @raw_overlay.setter
    def raw_overlay(self, raw):
        self._raw_overlay = raw

    @property
    def submission_parameters(self):
        """Job submission parameters.

        Submission parameters values for the job. A `dict` object
        that maps submission parameter names to values.

        .. versionadded:: 1.9
        """
        return self._submission_parameters

    @property
    def comment(self):
        """
        Comment for job configuration.

        The comment does not change the functionality of the job configuration.

        Returns:
            str: Comment text, `None` if it has not been set.

        .. versionadded:: 1.9
        """
        return self._comment

    @comment.setter
    def comment(self, value):
        if value:
            self._comment = str(value)
        else:
            self._comment = None

    def add(self, config):
        """
        Add this `JobConfig` into a submission configuration object.

        Args:
            config(dict): Submission configuration.

        Returns:
            dict: config.
        """
        config[ConfigParams.JOB_CONFIG] = self
        if self.space_name:
            config[ConfigParams.SPACE_NAME] = self.space_name
        return config

    def as_overlays(self):
        """Return this job configuration as a complete job configuration overlays object.

        Converts this job configuration into the full format supported by IBM Streams.
        The returned `dict` contains:

            * ``jobConfigOverlays`` key with an array containing a single job configuration overlay.
            * an optional ``comment`` key containing the comment ``str``.

        For example with this ``JobConfig``::

            jc = JobConfig(job_name='TestIngester')
            jc.comment = 'Test configuration'
            jc.target_pe_count = 2

        the returned `dict` would be::

            {"comment": "Test configuration",
                "jobConfigOverlays":
                    [{"jobConfig": {"jobName": "TestIngester"},
                    "deploymentConfig": {"fusionTargetPeCount": 2, "fusionScheme": "manual"}}]}

        The returned overlays object can be saved as JSON in a file
        using ``json.dump``. A file can be used with job submission
        mechanisms that support a job config overlays file, such as
        ``streamtool submitjob`` or the IBM Streams console.

        Example of saving a ``JobConfig`` instance as a file::
        
            jc = JobConfig(job_name='TestIngester')
            with open('jobconfig.json', 'w') as f:
                json.dump(jc.as_overlays(), f)


        Returns:
            dict: Complete job configuration overlays object built from this object.

        .. versionadded:: 1.9
        """
        return self._add_overlays({})

    def _add_overlays(self, config):
        """
        Add this as a jobConfigOverlays JSON to config.
        """
        if self._comment:
            config['comment'] = self._comment

        jco = {}
        config["jobConfigOverlays"] = [jco]

        if self._raw_overlay:
            jco.update(self._raw_overlay)

        jc = jco.get('jobConfig', {})

        if self.job_name is not None:
            jc["jobName"] = self.job_name
        if self.job_group is not None:
            jc["jobGroup"] = self.job_group
        if self.data_directory is not None:
            jc["dataDirectory"] = self.data_directory
        if self.preload:
            jc['preloadApplicationBundles'] = True
        if self.tracing is not None:
            jc['tracing'] = self.tracing

        if self.submission_parameters:
             sp = jc.get('submissionParameters', [])
             for name in self.submission_parameters:
                  sp.append({'name': str(name), 'value': self.submission_parameters[name]})
             jc['submissionParameters'] = sp

        if jc:
            jco["jobConfig"] = jc

        if self.target_pe_count is not None and self.target_pe_count >= 1:
            deployment = jco.get('deploymentConfig', {})
            deployment.update({'fusionScheme' : 'manual', 'fusionTargetPeCount' : self.target_pe_count})
            jco["deploymentConfig"] = deployment
        return config


class SubmissionResult(object):
    """Passed back to the user after a call to submit.
    Allows the user to use dot notation to access dictionary elements.

    Example accessing result files when using :py:const:`~ContextTypes.BUNDLE`::

        submission_result = submit(ContextTypes.BUNDLE, topology, config)
        print(submission_result.bundlePath)
        ...
        os.remove(submission_result.bundlePath)
        os.remove(submission_result.jobConfigPath)

    Result contains the generated toolkit location when using :py:const:`~ContextTypes.TOOLKIT`::

        submission_result = submit(ContextTypes.TOOLKIT, topology, config)
        print(submission_result.toolkitRoot)

"""
    def __init__(self, results):
        self.results = results
        self._submitter = None

    @property
    def job(self):
        """REST binding for the job associated with the submission.

        Returns:
            None: OSStreams has no Streams REST API.
        """
        return None

    def __getattr__(self, key):
        if key in self.__getattribute__("results"):
            return self.results[key]
        return self.__getattribute__(key)

    def __setattr__(self, key, value):
        if "results" in self.__dict__:
            results = self.results
            results[key] = value
        else:
            super(SubmissionResult, self).__setattr__(key, value)

    def __getitem__(self, item):
        return self.__getattr__(item)

    def __setitem__(self, key, value):
        return self.__setattr__(key, value)

    def __delitem__(self, key):
        if key in self.__getattribute__("results"):
            del self.results[key]
            return
        self.__delattr__(key)

    def __contains__(self, item):
        return item in self.results

    def __repr__(self):
        r = copy.copy(self.results)
        if 'streamsConnection' in r:
            del r['streamsConnection']
        return r.__repr__()


def run(topology, config=None, job_name=None, verify=None, ctxtype=ContextTypes.STANDALONE):
    """
    Run a topology.

    Runs a topology using :py:func:`submit` with context type :py:const:`~ContextTypes.STANDALONE` (by default).
    On OSStreams this is the only context type that runs the application
    (:py:const:`~ContextTypes.DISTRIBUTED` needs an IBM Streams instance).

    Args:
        topology(Topology): Application topology to be run.
        config(dict): Configuration for the build.
        job_name(str): Optional job name. If set will override any job name in `config`.
        verify: Ignored (SSL verification of a build service, not used by OSStreams).
        ctxtype(str): Context type for submission.

    Returns:
        2-element tuple containing

        - **job** (*Job*): ``None`` (OSStreams has no Streams REST API).
        - **result** (*SubmissionResult*): value returned from ``submit``.

    .. versionadded:: 1.14
    """
    config = config.copy() if config else dict()
    if job_name:
        if ConfigParams.JOB_CONFIG in config:
            # Ensure the original is not changed
            jc = JobConfig.from_overlays(config[ConfigParams.JOB_CONFIG].as_overlays())
            jc.job_name = job_name
            jc.add(config)
        else:
            JobConfig(job_name=job_name).add(config)

    sr = submit(ctxtype, topology, config=config)
    return sr.job, sr

