{-# LANGUAGE BlockArguments      #-}
{-# LANGUAGE GHC2024             #-}
{-# LANGUAGE NoFieldSelectors    #-}
{-# LANGUAGE OverloadedRecordDot #-}
{-# LANGUAGE OverloadedStrings   #-}

-- | The todo controller: effects plus form parsing, and the ihp-router mount
-- at @/app@ serving the HTML.
module Todo.Controller
  ( getTodosPage
  , getTodoListPartial
  , addTodo
  , toggleTodo
  , toggleAllTodos
  , deleteTodo
  , clearCompleted
  , editTodoForm
  , updateTodo
  , ihpApp
  ) where

import Data.Text qualified as T
import Network.HTTP.Types (status404)
import Network.Wai (Application, Request, Response, ResponseReceived)
import Web.FormUrlEncoded (FromForm)

import Home.Route (notFoundResponse)
import Htmx.Prelude (Html, viewResponse)
import IHP.Router.WAI (routeTrieMiddleware)
import Service.Hasql
import Service.Http
import Service.Logger
import Todo.Db
import Todo.Route (TodoRoute (..), todoRouteTrie)
import Todo.Type
import Todo.View

getTodosPage :: HasCallStack => Pool -> RouteHandler TodosView
getTodosPage pool = do
  logInfo "GET /todos page"
  items <- runDbOr500 pool getTodosSession
  logInfo $ "DB todos page todos=" <> T.show items
  pure $ TodosView items

getTodoListPartial :: HasCallStack => Pool -> RouteHandler TodoListView
getTodoListPartial pool = do
  logInfo "GET /todos/list"
  items   <- runDbOr500 pool getTodosSession
  logInfo $ "DB todos list todos=" <> T.show items
  pure $ TodoListView items Nothing False

addTodo :: HasCallStack => Pool -> AddTodoRequest -> RouteHandler TodoMutationView
addTodo pool request = do
  logInfo $ "POST /todos add title=" <> request.addTitle
  duplicateTodo <- runDbOr500 pool (getTodoByTitleSession request.addTitle)
  let isDuplicate = isJust duplicateTodo
  let addedAny = not (T.null request.addTitle) && not isDuplicate
  unless (T.null request.addTitle || isDuplicate) $
    runDbOr500 pool (addTodoSession request.addTitle)
  items <- runDbOr500 pool getTodosSession
  logInfo $ "DB add added=" <> T.show addedAny <> " duplicateTodo=" <> T.show duplicateTodo <> " todos=" <> T.show items
  pure TodoMutationView
    { todos = items
    , mutation = addMutationStatus request.addTitle isDuplicate
    , highlightedTodoId = fmap (.id) duplicateTodo
    , editingTodoId = Nothing
    , editingTitle = Nothing
    }

toggleTodo :: HasCallStack => Pool -> TodoId -> RouteHandler TodoMutationView
toggleTodo pool todoId = do
  logInfo $ "PATCH /todos/" <> show (unTodoId todoId) <> " toggle"
  runDbOr500 pool (toggleTodoSession todoId)
  items <- runDbOr500 pool getTodosSession
  logInfo $ "DB toggle todos=" <> T.show items
  pure $ mutationView TodoToggled items Nothing

toggleAllTodos :: HasCallStack => Pool -> RouteHandler TodoMutationView
toggleAllTodos pool = do
  logInfo "POST /todos/toggle-all"
  items <- runDbOr500 pool getTodosSession
  let allCompleted = not (null items) && all (.completed) items
  runDbOr500 pool (setAllTodosCompletedSession (not allCompleted))
  refreshed <- runDbOr500 pool getTodosSession
  logInfo $ "DB toggle-all allCompleted=" <> T.show allCompleted <> " todos=" <> T.show refreshed
  pure $ mutationView TodoToggled refreshed Nothing

deleteTodo :: HasCallStack => Pool -> TodoId -> RouteHandler TodoMutationView
deleteTodo pool todoId = do
  logInfo $ "DELETE /todos/" <> show (unTodoId todoId)
  runDbOr500 pool (deleteTodoSession todoId)
  items <- runDbOr500 pool getTodosSession
  logInfo $ "DB delete todos=" <> T.show items
  pure $ mutationView TodoDeleted items Nothing

clearCompleted :: HasCallStack => Pool -> RouteHandler TodoMutationView
clearCompleted pool = do
  logInfo "POST /todos/clear"
  runDbOr500 pool clearCompletedSession
  items <- runDbOr500 pool getTodosSession
  logInfo $ "DB clear todos=" <> T.show items
  pure $ mutationView TodoCleared items Nothing

editTodoForm :: HasCallStack => Pool -> TodoId -> RouteHandler TodoEditView
editTodoForm pool todoId = do
  logInfo $ "GET /todos/" <> show (unTodoId todoId) <> "/edit"
  mTodo <- runDbOr500 pool (getTodoSession todoId)
  logInfo $ "DB edit todo=" <> T.show mTodo
  case mTodo of
    Just todo -> pure $ TodoEditView todo
    Nothing   -> throwRouteError status404 "Todo not found"

updateTodo :: HasCallStack => Pool -> TodoId -> UpdateTodoRequest -> RouteHandler TodoMutationView
updateTodo pool todoId request = do
  let title' = request.updateTitle
  logInfo $ "PUT /todos/" <> show (unTodoId todoId) <> " title=" <> title'
  duplicateTodo <- runDbOr500 pool (getTodoByTitleExceptSession todoId title')
  let isDuplicate = isJust duplicateTodo
  let updated = not (T.null title') && not isDuplicate
  unless (T.null title' || isDuplicate) $
    runDbOr500 pool (updateTodoTitleSession todoId title')
  items <- runDbOr500 pool getTodosSession
  logInfo $ "DB update updated=" <> T.show updated <> " todos=" <> T.show items
  if updated
    then pure $ mutationView TodoUpdated items Nothing
    else pure (mutationView TodoUpdateDuplicate items (fmap (.id) duplicateTodo))
      { editingTodoId = Just (unTodoId todoId)
      , editingTitle = Just title'
      }

-- | Links rendered into every ihp-served view.
ihpLinks :: TodoLinks
ihpLinks = todoLinks "/app"

ihpApp :: Pool -> Application
ihpApp pool =
  routeTrieMiddleware
    (todoRouteTrie (dispatchTodo pool))
    notFoundApplication

dispatchTodo :: Pool -> TodoRoute -> Application
dispatchTodo pool TodosPageAction req respond =
  runView (todosViewHtml ihpLinks) (getTodosPage pool) req respond
dispatchTodo pool TodoListAction req respond =
  runView (todoListViewHtml ihpLinks) (getTodoListPartial pool) req respond
dispatchTodo pool AddTodoAction req respond =
  withParsedBody req (addTodo pool) (todoMutationViewHtml ihpLinks) respond
dispatchTodo pool ClearTodosAction req respond =
  runView (todoMutationViewHtml ihpLinks) (clearCompleted pool) req respond
dispatchTodo pool ToggleAllTodosAction req respond =
  runView (todoMutationViewHtml ihpLinks) (toggleAllTodos pool) req respond
dispatchTodo pool (ToggleTodoAction rawId) req respond =
  runView (todoMutationViewHtml ihpLinks) (toggleTodo pool (toTodoId rawId)) req respond
dispatchTodo pool (DeleteTodoAction rawId) _req respond =
  runView (todoMutationViewHtml ihpLinks) (deleteTodo pool (toTodoId rawId)) _req respond
dispatchTodo pool (EditTodoAction rawId) _req respond =
  runView (todoEditViewHtml ihpLinks) (editTodoForm pool (toTodoId rawId)) _req respond
dispatchTodo pool (UpdateTodoAction rawId) req respond =
  withParsedBody req (updateTodo pool (toTodoId rawId)) (todoMutationViewHtml ihpLinks) respond

runView :: (a -> Html ()) -> RouteHandler a -> Application
runView renderHtml action _req respond = do
  result <- runRouteHandler action
  respond case result of
    Left err    -> errorResponse err
    Right value -> viewResponse renderHtml value

withParsedBody :: FromForm a => Request -> (a -> RouteHandler b) -> (b -> Html ()) -> (Response -> IO ResponseReceived) -> IO ResponseReceived
withParsedBody req action renderHtml respond = do
  parsed <- runRouteHandler (parseRequestBody req)
  case parsed of
    Left err    -> respond (errorResponse err)
    Right value -> runView renderHtml (action value) req respond

notFoundApplication :: Application
notFoundApplication _req respond =
  respond notFoundResponse
