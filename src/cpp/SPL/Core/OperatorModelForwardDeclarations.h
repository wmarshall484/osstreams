/*
 * Copyright 2021 IBM Corporation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

class OutputFunctions;
class Context;
class Enumeration;
class CustomOutput;
class ExpressionMode;
class WindowExpressionMode;
class IncrementalCompilationStrategy;
class InputPorts;
class InputPortOpenSet;
class InputPortSet;
class OutputPorts;
class OutputPortOpenSet;
class OutputPortSet;
class Parameter;
class Parameters;
class SingleThreadedMode;
class TupleMode;
class WindowingMode;
class WindowPunctuationInputMode;
class WindowPunctuationOutputMode;
class JavaOpExecutionSettings;

typedef std::shared_ptr<Context> ContextPtr;
typedef std::shared_ptr<Enumeration> EnumerationPtr;
typedef std::shared_ptr<CustomOutput> CustomOutputPtr;
typedef std::shared_ptr<Common::Library> LibraryPtr;
typedef std::shared_ptr<SingleThreadedMode> SingleThreadedModePtr;
typedef std::shared_ptr<IncrementalCompilationStrategy> IncrementalCompilationStrategyPtr;
typedef std::shared_ptr<Parameters> ParametersPtr;
typedef std::shared_ptr<Parameter> ParameterPtr;
typedef std::shared_ptr<ExpressionMode> ExpressionModePtr;
typedef std::shared_ptr<WindowExpressionMode> WindowExpressionModePtr;
typedef std::shared_ptr<InputPorts> InputPortsPtr;
typedef InputPortOpenSet InputPort;
typedef std::shared_ptr<InputPort> InputPortPtr;
typedef std::shared_ptr<InputPortOpenSet> InputPortOpenSetPtr;
typedef std::shared_ptr<InputPortSet> InputPortSetPtr;
typedef std::shared_ptr<TupleMode> TupleModePtr;
typedef std::shared_ptr<WindowingMode> WindowingModePtr;
typedef std::shared_ptr<WindowPunctuationInputMode> WindowPunctuationInputModePtr;
typedef std::shared_ptr<OutputPorts> OutputPortsPtr;
typedef OutputPortOpenSet OutputPort;
typedef std::shared_ptr<OutputPort> OutputPortPtr;
typedef std::shared_ptr<OutputPortOpenSet> OutputPortOpenSetPtr;
typedef std::shared_ptr<OutputPortSet> OutputPortSetPtr;
typedef std::shared_ptr<OutputFunctions> OutputFunctionsPtr;
typedef std::shared_ptr<WindowPunctuationOutputMode> WindowPunctuationOutputModePtr;
typedef std::shared_ptr<JavaOpExecutionSettings> JavaOpExecutionSettingsPtr;
